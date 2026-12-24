package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ProjectsCache
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.parseObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Turn back into chats": when it is offered, what the person is told, and the notes about a chat's files. */
class ToChatsTest {
    private val fake = FakeProjects()
    private val on = ServerFeatures(projects = true, projectToChats = true)
    private fun p(state: String = "idle", chats: Int = 0, archived: Boolean = false, detail: String? = null, cloneFailed: String? = null) =
        ProjectParse.project(fake.project("p1", "Soda tracker", state = state, chatCount = chats, archived = archived, detail = detail, cloneFailed = cloneFailed))!!

    @Test fun `offered only by a server that can, and never for a download that did not finish`() {
        assertTrue(ProjectLogic.canToChats(p(), on)); assertTrue(ProjectLogic.canToChats(p(archived = true), on))
        assertFalse(ProjectLogic.canToChats(p(), ServerFeatures(projects = true)))
        assertFalse(ProjectLogic.canToChats(p(state = "cloning"), on)); assertFalse(ProjectLogic.canToChats(p(state = "needs_you", detail = "clone_failed", cloneFailed = "No access"), on))
    }

    @Test fun `the question says what happens to the chats and the files`() {
        assertEquals("Its 3 chats move to Chats with everything in them. The files stay on the server. The project goes to the archive.", ProjectLogic.toChatsAsk(p(chats = 3)))
        assertEquals("Its chat moves to Chats with everything in it. The files stay on the server. The project goes to the archive.", ProjectLogic.toChatsAsk(p(chats = 1)))
        assertEquals("There are no chats in it. The files stay on the server.", ProjectLogic.toChatsAsk(p(archived = true)))
        assertEquals("2 chats moved to Chats", ProjectLogic.toChatsDone(p(), 2)); assertEquals("Soda tracker archived", ProjectLogic.toChatsDone(p(), 0))
    }

    @Test fun `the notes about a chat's files`() {
        fun notes(files: String) = ProjectLogic.fileNotes(ProjectParse.draft(parseObject("""{"name":"A","files":$files}""")!!))
        assertEquals(emptyList<String>(), notes("""{"count":2,"complete":true}""")); assertEquals(emptyList<String>(), ProjectLogic.fileNotes(null))
        assertEquals("also when it found none", listOf("There may be files Hearth can't see. Those are not brought along."), notes("""{"count":0,"complete":false}"""))
        assertEquals(listOf("The AGENTS.md this chat wrote is not brought along. The project has its own."), notes("""{"count":2,"complete":true,"agentsMd":"notes/AGENTS.md"}"""))
    }

    @Test fun `what the server can do is on the phone's copy too`() {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "hearth-tochats-${System.nanoTime()}")
        try {
            val c = ProjectsCache(dir); c.save("personal", ServerFeatures(projects = true, voiceModels = true, projectToChats = true), emptyList())
            assertEquals(true to true, c.load("personal")!!.first.let { it.voiceModels to it.projectToChats })
            assertNull(c.load("work"))
        } finally { dir.deleteRecursively() }
    }
}
