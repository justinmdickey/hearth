package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #7: the work board, from the fenced form and from a `board` ui node. Invented data only. */
class BoardTest {
    private fun one(md: String) = Markdown.parse(md).single()

    private val fenced = """
        ```board Work board
        Widget states | chips, plain steps | deployed | 1.15.0
        Cancel queued messages | CI green | ready | Ship: cancel queued messages
        Colour exploration | issue #5 | next
        footer: Ship the vision fix to unblock colour work
        ```
    """.trimIndent()

    @Test fun `fenced board parses lanes, versions, send text and footer`() {
        val b = one(fenced) as BoardBlock
        assertEquals("Work board", b.title)
        assertEquals(3, b.rows.size)
        assertEquals(BoardRow("Widget states", "chips, plain steps", BoardStatus.Deployed, "1.15.0", null), b.rows[0])
        assertEquals(BoardRow("Cancel queued messages", "CI green", BoardStatus.Ready, null, "Ship: cancel queued messages"), b.rows[1])
        assertEquals(BoardRow("Colour exploration", "issue #5", BoardStatus.Next, null, null), b.rows[2])
        assertEquals("Ship the vision fix to unblock colour work", b.footer)
    }

    @Test fun `fenced board without a footer or a title still parses`() {
        val b = one("```board\nDone thing | CI green | deployed\n```") as BoardBlock
        assertNull(b.title); assertNull(b.footer); assertEquals(BoardStatus.Deployed, b.rows.single().status)
    }

    @Test fun `a malformed board shows as code`() {
        assertTrue(one("```board\nNope | detail | waiting\n```") is MdBlock.Code)          // unknown status
        assertTrue(one("```board\n| detail | ready\n```") is MdBlock.Code)                 // empty title
        assertTrue(one("```board\nReady thing | d | next | extra\nMore | d | ready\n```") is MdBlock.Code) // next takes no extra
        assertTrue(one("```board\nOne | a | next\nTwo | b | deployed\nThree | c | ready\nFour | d | next\nFive | e | ready\nSix | f | next\nSeven | g | ready\nEight | h | next\nNine | i | ready\nTen | j | next\nEleven | k | ready\nTwelve | l | next\nThirteen | m | ready\n```") is MdBlock.Code) // over 12 rows
    }

    @Test fun `a board ui node parses and rejects bad rows`() {
        val b = Ui18.parse("x", """{"type":"board","rows":[{"title":"Widget states","detail":"chips","status":"deployed","version":"1.15.0"},{"title":"Vision fix","detail":"PR #1 green","status":"ready","send":"Ship: vision fix (hearth-server PR #1)"}],"footer":"One sentence."}""")
        assertNotNull(b)
        val board = Ui18.boardOf(b!!.root)
        assertNotNull(board)
        assertEquals(BoardStatus.Deployed, board!!.rows[0].status)
        assertEquals("Ship: vision fix (hearth-server PR #1)", board.rows[1].send)
        assertEquals("One sentence.", board.footer)
        assertNull(Ui18.parse("x", """{"type":"board","rows":[]}"""))
        assertNull(Ui18.parse("x", """{"type":"board","rows":[{"title":"t","status":"later"}]}"""))
    }

    @Test fun `send is only honoured on ready rows`() {
        val b = Ui18.block("x", """{"type":"board","rows":[{"title":"Out","status":"deployed","send":"Ship: nope"},{"title":"Next thing","status":"next","send":"Ship: nope"}]}""") as UiBlock
        val board = Ui18.boardOf(b.root)!!
        assertNull(board.rows[0].send); assertNull(board.rows[1].send)
    }
}