package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.Ui18
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #27 part 4: the overlap primitive. Invented data only. */
class UiPrimitivesTest {
    private fun overlap(window: String = "\"start\":\"09:00\",\"end\":\"12:00\"", people: String = """[{"name":"Alex","free":[["09:00","10:30"],["11:00","12:00"]]},{"name":"Sam","free":[["09:30","11:00"]]}]""") =
        """{"type":"overlap","title":"Team overlap","window":{$window},"people":$people}"""

    @Test fun `parse accepts a valid overlap`() {
        val block = Ui18.parse("", overlap())
        assertNotNull(block)
        assertEquals("overlap", block!!.root.type)
        val data = Ui18.overlapOf(block.root)
        assertNotNull(data)
        assertEquals(9 * 60, data!!.start)
        assertEquals(12 * 60, data.end)
        assertEquals(2, data.people.size)
        assertEquals("Alex", data.people[0].name)
        assertEquals(2, data.people[0].free.size)
    }

    @Test fun `parse rejects bad HH MM`() {
        assertNull(Ui18.parse("", overlap(window = "\"start\":\"9:00\",\"end\":\"12:00\"")))
        assertNull(Ui18.parse("", overlap(window = "\"start\":\"25:00\",\"end\":\"26:00\"")))
        assertNull(Ui18.parse("", overlap(window = "\"start\":\"09:60\",\"end\":\"12:00\"")))
    }

    @Test fun `parse rejects window start not before end`() {
        assertNull(Ui18.parse("", overlap(window = "\"start\":\"12:00\",\"end\":\"09:00\"")))
        assertNull(Ui18.parse("", overlap(window = "\"start\":\"09:00\",\"end\":\"09:00\"")))
    }

    @Test fun `parse rejects a free interval outside the window`() {
        assertNull(Ui18.parse("", overlap(people = """[{"name":"Alex","free":[["08:00","09:30"]]}]""")))
        assertNull(Ui18.parse("", overlap(people = """[{"name":"Alex","free":[["11:00","12:30"]]}]""")))
        assertNull(Ui18.parse("", overlap(people = """[{"name":"Alex","free":[["10:30","10:00"]]}]""")))
    }

    @Test fun `parse rejects no people and blank names`() {
        assertNull(Ui18.parse("", overlap(people = "[]")))
        assertNull(Ui18.parse("", overlap(people = """[{"name":" ","free":[]}]""")))
    }
}