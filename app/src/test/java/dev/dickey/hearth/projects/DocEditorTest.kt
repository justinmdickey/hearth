package dev.dickey.hearth.projects

import dev.dickey.hearth.feature.projects.Doc
import dev.dickey.hearth.feature.projects.DocEditor
import dev.dickey.hearth.feature.projects.DraftStore
import dev.dickey.hearth.net.ProjectsException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Projects, part 2: the editor of AGENTS.md and of instructions. The one rule under test: typed text is never lost. */
class DocEditorTest {
    private val dir = File(System.getProperty("java.io.tmpdir"), "hearth-drafts-test-${System.nanoTime()}")
    @After fun tearDown() { dir.deleteRecursively() }

    /** A small server: one text with a version that moves on every save. */
    private class Remote(var text: String = "one\n", var rev: Int = 1, var exists: Boolean = true) {
        var failRead: ProjectsException? = null; var failWrite: ProjectsException? = null; var writes = 0
        fun doc() = Doc(text, if (exists) "v$rev" else "none", exists)
        fun read(): Doc { failRead?.let { throw it }; return doc() }
        fun write(t: String, base: String?): Doc {
            failWrite?.let { throw it }
            if (base != doc().version) throw ProjectsException("It changed on the server.", 409, "conflict", null)
            writes++; text = t; rev++; exists = true; return doc()
        }
        fun elsewhere(t: String) { text = t; rev++; exists = true }
    }
    private fun editor(r: Remote, key: String = "agents-p1") = DocEditor(key, DraftStore(dir), read = { r.read() }, write = { t, b -> r.write(t, b) }, current = { r.doc() })

    @Test fun `open, edit, save`() = runBlocking {
        val r = Remote(); val e = editor(r)
        e.open()
        assertEquals("one\n", e.state.value.text); assertFalse(e.state.value.canSave)
        e.edit("one\ntwo\n")
        assertTrue(e.state.value.canSave)
        assertTrue(e.save())
        assertEquals("one\ntwo\n", r.text); assertFalse(e.state.value.dirty); assertTrue(e.state.value.savedOnce)
        assertNull("a saved text leaves no draft behind", DraftStore(dir).load("agents-p1"))
    }

    @Test fun `a save that cannot reach the server keeps the text and says so`() = runBlocking {
        val r = Remote(); val e = editor(r)
        e.open(); e.edit("mine")
        r.failWrite = ProjectsException("Can't reach the server. Check the connection and try again.")
        assertFalse(e.save())
        assertEquals("mine", e.state.value.text)
        assertTrue(e.state.value.problem!!.contains("kept on this phone"))
        assertEquals("mine", DraftStore(dir).load("agents-p1")?.text)
        r.failWrite = null
        assertTrue("Try again saves it", e.save()); assertEquals("mine", r.text)
    }

    @Test fun `a server error on save keeps the text too`() = runBlocking {
        val r = Remote(); val e = editor(r)
        e.open(); e.edit("mine")
        r.failWrite = ProjectsException("AGENTS.md can be at most 200,000 characters.", 413, "too_large", null)
        assertFalse(e.save())
        assertEquals("mine", e.state.value.text); assertTrue(e.state.value.problem!!.startsWith("AGENTS.md can be at most"))
        assertTrue(e.state.value.canSave)
    }

    @Test fun `typed text comes back after the app was closed`() = runBlocking {
        val r = Remote()
        editor(r).apply { open(); edit("half a thought") }
        val again = editor(r)   // a new process: nothing in memory
        again.open()
        assertEquals("half a thought", again.state.value.text)
        assertTrue(again.state.value.restored); assertTrue(again.state.value.canSave)
        again.discard()
        assertEquals("one\n", again.state.value.text); assertFalse(again.state.value.restored)
        assertNull(DraftStore(dir).load("agents-p1"))
    }

    @Test fun `typed text comes back even when the server cannot be reached`() = runBlocking {
        val r = Remote()
        editor(r).apply { open(); edit("typed on the train") }
        r.failRead = ProjectsException("Can't reach the server. Check the connection and try again.")
        val again = editor(r); again.open()
        assertEquals("typed on the train", again.state.value.text)
        assertFalse("the text is on screen, not an error page", again.state.value.loadFailed)
        r.failRead = null
        again.open(); assertTrue(again.save()); assertEquals("typed on the train", r.text)
    }

    @Test fun `a refused save offers both versions and never merges`() = runBlocking {
        val r = Remote(); val e = editor(r)
        e.open(); e.edit("mine")
        r.elsewhere("theirs")
        assertFalse(e.save())
        val s = e.state.value
        assertEquals("mine", s.text); assertEquals("theirs", s.theirs?.text); assertTrue(s.refused)
        assertFalse("Save is off until the person chooses", s.canSave)
        assertEquals(0, r.writes)
    }

    @Test fun `keep mine saves over the newest version and sets the other aside`() = runBlocking {
        val r = Remote(); val e = editor(r)
        e.open(); e.edit("mine"); r.elsewhere("theirs"); e.save()
        assertTrue(e.keepMine())
        assertEquals("mine", r.text); assertEquals("mine", e.state.value.kept); assertEquals("theirs", e.aside()?.text)
        e.deleteAside(); assertNull(e.aside())
    }

    @Test fun `keep the saved one sets mine aside, not deleted`() = runBlocking {
        val r = Remote(); val e = editor(r)
        e.open(); e.edit("mine"); r.elsewhere("theirs"); e.save()
        e.useTheirs()
        assertEquals("theirs", e.state.value.text); assertEquals("saved", e.state.value.kept); assertFalse(e.state.value.dirty)
        assertEquals("mine", e.aside()?.text)
        assertEquals("theirs", r.text)
    }

    @Test fun `it changed again while comparing`() = runBlocking {
        val r = Remote(); val e = editor(r)
        e.open(); e.edit("mine"); r.elsewhere("theirs"); e.save()
        r.elsewhere("theirs, again")
        assertFalse(e.keepMine())
        assertEquals("mine", e.state.value.text); assertEquals("theirs, again", e.state.value.theirs?.text)
        assertTrue(e.keepMine()); assertEquals("mine", r.text)
    }

    @Test fun `a draft typed on an older version is noticed when opened again`() = runBlocking {
        val r = Remote()
        editor(r).apply { open(); edit("mine") }
        r.elsewhere("theirs")
        val again = editor(r); again.open()
        assertEquals("mine", again.state.value.text); assertEquals("theirs", again.state.value.theirs?.text)
        assertFalse(again.state.value.refused)
    }

    @Test fun `a change elsewhere loads quietly when nothing was typed, and asks when something was`() = runBlocking {
        val r = Remote(); val e = editor(r)
        e.open()
        r.elsewhere("two\n"); e.changedElsewhere("v2")
        assertEquals("two\n", e.state.value.text); assertNull(e.state.value.theirs)
        e.edit("mine")
        r.elsewhere("three\n"); e.changedElsewhere("v3")
        assertEquals("mine", e.state.value.text); assertEquals("three\n", e.state.value.theirs?.text)
        // The same news twice changes nothing.
        e.changedElsewhere("v3"); assertEquals("mine", e.state.value.text)
    }

    @Test fun `a file that does not exist yet is written with the version none`() = runBlocking {
        val r = Remote(text = "", exists = false); val e = editor(r)
        e.open()
        assertTrue(e.state.value.isNew); assertFalse(e.state.value.canSave)
        e.edit("# New\n"); assertTrue(e.save()); assertTrue(r.exists); assertEquals("# New\n", r.text)
    }

    @Test fun `a first load that fails shows why and can be tried again`() = runBlocking {
        val r = Remote(); val e = editor(r)
        r.failRead = ProjectsException("The server had a problem. Try again.", 500)
        e.open()
        assertTrue(e.state.value.loadFailed); assertEquals("The server had a problem. Try again.", e.state.value.problem)
        r.failRead = null; e.open()
        assertFalse(e.state.value.loadFailed); assertEquals("one\n", e.state.value.text)
    }

    @Test fun `two documents never share a draft`() = runBlocking {
        val a = Remote("a"); val b = Remote("b")
        editor(a, "agents-p1").apply { open(); edit("for one") }
        val other = editor(b, "agents-p2"); other.open()
        assertEquals("b", other.state.value.text)
    }
}
