package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.InboxMark
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.feature.projects.Tone
import dev.dickey.hearth.feature.projects.ProjectReturn
import dev.dickey.hearth.feature.projects.startsInChat
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.RepoItem
import dev.dickey.hearth.model.RepoSource
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** Projects, part 2: every sentence the side menu and the project page say, with no screen. */
class ProjectLogicTest {
    private val fake = FakeProjects()
    private val utc = ZoneId.of("UTC")
    private val at = 1_798_003_600_000L   // the fake's "now"
    private val today = java.time.Instant.ofEpochMilli(at).atZone(utc).toLocalDate()
    private fun p(o: JsonObject): Project = ProjectParse.project(o)!!
    private fun line(o: JsonObject, now: Long = at) = ProjectLogic.stateLine(p(o), now, today, utc)

    @Test fun `needs you always says why`() {
        assertEquals("Needs you · checks failed", line(fake.project("a", "A", state = "needs_you", detail = "checks_failed")).text)
        assertEquals("Needs you · shipping failed", line(fake.project("a", "A", state = "needs_you", detail = "ship_failed")).text)
        assertEquals("Needs you · shipping failed", line(fake.project("a", "A", state = "needs_you", detail = "ship_interrupted")).text)
        assertEquals("Needs you · shipping stopped", line(fake.project("a", "A", state = "needs_you", detail = "ship_stopped")).text)
        assertEquals("Needs you · download failed", line(fake.project("a", "A", state = "needs_you", detail = "clone_failed")).text)
        assertEquals("Needs you · waiting for your OK", line(fake.project("a", "A", state = "needs_you", detail = "approval")).text)
        // A reason this app does not know still gets one.
        assertEquals("Needs you · waiting for your OK", line(fake.project("a", "A", state = "needs_you", detail = "something_new")).text)
        assertEquals(Tone.Act, line(fake.project("a", "A", state = "needs_you", detail = "approval")).tone)
    }

    @Test fun `the other states read as the design says`() {
        assertEquals("Ready to ship", line(fake.project("a", "A", state = "ready_to_ship", files = 5, checks = "passed")).text)
        assertEquals("Downloading · 45%", line(fake.project("a", "A", state = "cloning", clonePercent = 45)).text)
        assertEquals("Working · 4 min", line(fake.project("a", "A", state = "working", stateSince = at - 4 * 60_000)).text)
        assertEquals("Working", line(fake.project("a", "A", state = "working", stateSince = at - 5_000)).text)
        assertEquals(Tone.Live, line(fake.project("a", "A", state = "working")).tone)
        val ship = fake.shipRun("s1", "1.4.0", "running", "Check it" to "done", "Name it" to "running", "Send it" to "pending")
        assertEquals("Shipping · step 2 of 3", line(fake.project("a", "A", state = "working", ship = ship)).text)
        assertEquals("New · no changes yet", line(fake.project("a", "A")).text)
        assertEquals("Last worked yesterday", line(fake.project("a", "A", lastWorkedAt = at - 24 * 3_600_000L, files = 2)).text)
        assertEquals("Archived", line(fake.project("a", "A", archived = true, state = "ready_to_ship")).text)
    }

    @Test fun `an unknown state is quiet, never ready`() {
        val l = line(JsonObject(fake.project("a", "A") + ("state" to kotlinx.serialization.json.JsonPrimitive("something_new"))))
        assertEquals(Tone.Quiet, l.tone)
        assertFalse(l.text.contains("Ready"))
    }

    @Test fun `the side menu puts what needs the person first`() {
        val list = listOf(
            p(fake.project("idle-old", "Old", lastWorkedAt = at - 9_000_000)), p(fake.project("work", "W", state = "working")), p(fake.project("ready", "R", state = "ready_to_ship")),
            p(fake.project("dl", "D", state = "cloning", clonePercent = 3)), p(fake.project("needs", "N", state = "needs_you", detail = "approval")), p(fake.project("idle-new", "New", lastWorkedAt = at + 5_000)),
        )
        assertEquals(listOf("needs", "ready", "work", "dl", "idle-new", "idle-old"), ProjectLogic.order(list).map { it.id })
        assertEquals(5, ProjectLogic.MENU_PROJECTS)
    }

    @Test fun `archive is off while something runs`() {
        assertTrue(ProjectLogic.canArchive(p(fake.project("a", "A"))))
        assertTrue(ProjectLogic.canArchive(p(fake.project("a", "A", state = "needs_you", detail = "checks_failed"))))
        assertFalse(ProjectLogic.canArchive(p(fake.project("a", "A", state = "working"))))
        assertFalse(ProjectLogic.canArchive(p(fake.project("a", "A", state = "cloning", clonePercent = 10))))
        assertFalse(ProjectLogic.canArchive(p(fake.project("a", "A", archived = true))))
    }

    @Test fun `a project that was just added opens on a new chat only when it has none and can have one`() {
        assertTrue(startsInChat(p(fake.project("a", "A"))))
        assertFalse("never an old chat", startsInChat(p(fake.project("a", "A", lastChatId = "c7"))))
        assertFalse(startsInChat(p(fake.project("a", "A", state = "cloning", clonePercent = 1))))
        assertFalse(startsInChat(p(fake.project("a", "A", archived = true))))
        assertFalse(startsInChat(p(fake.project("a", "A", state = "needs_you", detail = "clone_failed"))))
    }

    @Test fun `on the page what needs the person comes first, then what works, then the newest`() {
        val chats = listOf(ChatSummary("new", "a", lastAt = 9), ChatSummary("work", "b", lastAt = 8, running = true), ChatSummary("old", "c", lastAt = 5), ChatSummary("ask", "d", lastAt = 1, running = true, inbox = InboxMark(InboxMark.NEEDS, "approval")))
        assertEquals(listOf("ask", "work", "new", "old"), ProjectLogic.pageOrder(chats).map { it.id })
    }

    @Test fun `Back leads to the page only from the chat that was opened there`() {
        val under = ProjectReturn.Under("x", null, null); val named = ProjectReturn("p1", "c1", listOf("project/p1"), under)
        assertTrue(named.holds("c1", null, 3, null)); assertFalse(named.holds("c2", null, 0, null)); assertFalse(named.holds(null, "p1", 0, null))
        val fresh = ProjectReturn("p1", null, listOf("project/p1"), under, blanks = 4)
        assertTrue("empty", fresh.holds(null, "p1", 4, null)); assertTrue("just made", fresh.holds("n1", null, 4, null)); assertTrue("in the list", fresh.holds("n1", null, 4, ChatSummary("n1", "N", projectId = "p1")))
        assertFalse("moved out of the project with its chip", fresh.holds(null, null, 4, null)); assertFalse(fresh.holds("n1", null, 4, ChatSummary("n1", "N")))
        assertFalse("a later new chat", fresh.holds(null, "p1", 5, null)); assertFalse(fresh.holds("n2", null, 5, null))
    }

    @Test fun `the page's chats follow the live list`() {
        fun c(id: String, project: String?, at: Long, deleted: Long? = null) = ChatSummary(id, id, lastAt = at, projectId = project, deletedAt = deleted)
        val page = listOf(c("old", "p1", 10), c("moved", "p1", 20), c("gone", "p1", 30), c("kept", "p1", 5))
        val live = listOf(c("old", "p1", 50), c("moved", "p2", 60), c("new", "p1", 70), c("plain", null, 80), c("gone", "p1", 30, deleted = 1))
        // "kept" is not in the live list (it only holds the first page): it stays. "moved" left the project. "gone" was deleted.
        assertEquals(listOf("new", "old", "kept"), ProjectLogic.pageChats(page, live, "p1").map { it.id })
        assertEquals(listOf("new", "old"), ProjectLogic.pageChats(null, live, "p1").map { it.id })
    }

    @Test fun `repo rows and names`() {
        val r = RepoItem("github", "sam/weather-wall", "weather-wall", true, at - 3 * 24 * 3_600_000L, "main", null, null)
        assertEquals("GitHub · private · changed " + today.minusDays(3).dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH), ProjectLogic.repoLine(r, today, utc))
        assertEquals("Forgejo · public", ProjectLogic.repoLine(r.copy(source = "forgejo", private = false, updatedAt = null), today, utc))
        assertEquals("recipe-box", ProjectLogic.slug("  Recipe Box! "))
        assertEquals("Give it a name", ProjectLogic.nameProblem("  "))
        assertNull(ProjectLogic.nameProblem("x".repeat(60)))
        assertTrue(ProjectLogic.nameProblem("x".repeat(61)) != null)
        assertTrue(ProjectLogic.sourceNotes(listOf(RepoSource("github", "GitHub", "ok", "sam", null))).isEmpty())
        assertEquals(1, ProjectLogic.sourceNotes(listOf(RepoSource("github", "GitHub", "ok", "sam", null), RepoSource("forgejo", "Forgejo", "not_signed_in", null, "Not signed in for Personal"))).size)
    }

    @Test fun `the starter AGENTS_md has the headings the server reads commands from`() {
        val t = ProjectLogic.starterAgents("Tide clock")
        assertTrue(t.startsWith("# Tide clock\n"))
        assertTrue(t.indexOf("## How to work here") < t.indexOf("## Checks") && t.indexOf("## Checks") < t.indexOf("## How to ship"))
        assertEquals(2, Regex("```sh\n```").findAll(t).count())
    }

    @Test fun `times are 12-hour`() {
        assertEquals("12:46 AM", ProjectLogic.clock(LocalDate.of(2026, 12, 23).atTime(0, 46).atZone(utc).toInstant().toEpochMilli(), utc))
        assertEquals("1:05 PM", ProjectLogic.clock(LocalDate.of(2026, 12, 23).atTime(13, 5).atZone(utc).toInstant().toEpochMilli(), utc))
    }

    @Test fun `a project whose files are not on the server offers nothing that needs them`() {
        val fake = FakeProjects()
        fun p(o: JsonObject) = ProjectParse.project(o)!!
        val downloading = p(fake.project("a", "weather-wall", state = "cloning", clonePercent = 10))
        val failed = p(fake.project("b", "weather-wall", state = "needs_you", detail = "clone_failed", cloneFailed = "The connection dropped."))
        val archived = p(fake.project("c", "Week planner (old)", archived = true))
        val plain = p(fake.project("d", "Soda tracker"))
        assertEquals(listOf(false, false, true, true), listOf(downloading, failed, archived, plain).map(ProjectLogic::hasFiles))
        assertEquals(listOf(false, false, false, true), listOf(downloading, failed, archived, plain).map(ProjectLogic::canNewChat))
        assertEquals("an archived project runs no checks", listOf(false, false, false, true), listOf(downloading, failed, archived, plain).map(ProjectLogic::showsChecks))
    }

    @Test fun `search finds projects by name, and archived ones in their own list`() {
        val fake = FakeProjects()
        fun p(o: JsonObject) = ProjectParse.project(o)!!
        val live = listOf(p(fake.project("a", "Week planner")), p(fake.project("b", "Soda tracker")))
        val old = listOf(p(fake.project("c", "Week planner (old)", archived = true)), p(fake.project("d", "Bird log", archived = true)))
        val (found, archived) = ProjectLogic.search(" week ", live, old)
        assertEquals(listOf("a"), found.map { it.id }); assertEquals(listOf("c"), archived.map { it.id })
        assertEquals("nothing typed, nothing found", emptyList<Project>() to emptyList<Project>(), ProjectLogic.search("  ", live, old))
        assertEquals("a restored project the archived list still holds is shown once", emptyList<String>(), ProjectLogic.search("soda", live, listOf(live[1])).second.map { it.id })
    }
}
