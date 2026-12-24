package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ProjectsCache
import dev.dickey.hearth.data.ProjectsRepository
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.projects.AutoShipAsk
import dev.dickey.hearth.feature.projects.ChangesLogic
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.feature.projects.ProjectWork
import dev.dickey.hearth.feature.projects.Tone
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.ReleaseFiles
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.ProfilesApi
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Auto ship: what the switch sends, that a yes is only ever to the files that were shown, and what an older server gets. */
class AutoShipTest {
    private val fake = FakeProjects().also { it.features["shipChat"] = 1 }
    private val server = fake.server()
    private val cfg = ServerConfig(server.url("/").toString().trimEnd('/'), "test-token")
    private val api = ProjectsApi(OkHttpClient()) { cfg }
    private val info = ProfilesApi(OkHttpClient()) { cfg }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val repo = ProjectsRepository(api, { info.serverInfo().features }, { "personal" }, null, MutableSharedFlow<Frame>(extraBufferCapacity = 16), MutableSharedFlow<Int>(extraBufferCapacity = 8), scope)
    private val on = ServerFeatures(projects = true, ship = true, shipChat = true)

    @After fun tearDown() { scope.cancel(); runCatching { server.close() } }

    private fun work(auto: Boolean = false, version: String = "rf1", changed: List<String> = emptyList()): ProjectWork = runBlocking {
        fake.project("p1", "Soda tracker", agentsLines = 10); fake.autoShip("p1", auto, version, changed)
        repo.refresh(); ProjectWork("p1", api, repo, scope)
    }
    private fun now(): Project = repo.state.value.byId("p1")!!
    private fun patches() = fake.bodies.map { it.toString() }
    private fun p(auto: Boolean = false, changed: List<String> = emptyList(), state: String = "idle", archived: Boolean = false, agentsLines: Int = 10): Project {
        fake.project("p1", "Soda tracker", state = state, archived = archived, agentsLines = agentsLines); return ProjectParse.project(fake.autoShip("p1", auto, "rf1", changed))!!
    }

    @Test fun `the server's words are read, and are quiet when they are not there`() {
        val p = p(auto = true, changed = listOf("release.sh"))
        assertTrue(p.autoShip); assertTrue(p.autoShipPaused); assertEquals(ReleaseFiles("rf1", listOf("release.sh")), p.releaseFiles)
        val old = ProjectParse.project(fake.project("p2", "Garden cam"))!!
        assertFalse(old.autoShip); assertFalse(old.autoShipPaused); assertNull(old.releaseFiles)
        assertTrue(ServerFeatures.of(parseObject("""{"projects":1,"shipChat":1}""")).shipChat); assertFalse(ServerFeatures.of(parseObject("""{"projects":1}""")).shipChat)
    }

    @Test fun `offered only by a server that can, where there are instructions and files`() {
        assertTrue(ProjectLogic.showsAutoShip(p(), on))
        assertFalse("an older server", ProjectLogic.showsAutoShip(p(), ServerFeatures(projects = true, ship = true)))
        assertFalse("the files were never named", ProjectLogic.showsAutoShip(p().copy(releaseFiles = null), on))
        assertFalse(ProjectLogic.showsAutoShip(p(archived = true), on)); assertFalse(ProjectLogic.showsAutoShip(p(state = "cloning"), on))
        assertFalse("no AGENTS.md says how", ProjectLogic.showsAutoShip(p(agentsLines = 0), on))
        assertTrue("on already: it can always be switched off", ProjectLogic.showsAutoShip(p(auto = true, agentsLines = 0), on))
    }

    @Test fun `the feature is on the phone's copy too`() {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "hearth-autoship-${System.nanoTime()}")
        try { val c = ProjectsCache(dir); c.save("personal", on, emptyList()); assertTrue(c.load("personal")!!.first.shipChat) } finally { dir.deleteRecursively() }
    }

    @Test fun `switching it on asks first, and sends the version that was shown`() = runBlocking {
        val w = work()
        w.askAutoShip(now().releaseFiles!!)
        assertEquals(AutoShipAsk(ReleaseFiles("rf1")), w.state.value.autoAsk); assertEquals("nothing is sent by asking", emptyList<String>(), patches())
        w.autoShip(true, w.state.value.autoAsk!!.files.version)
        assertEquals(listOf("""{"autoShip":true,"releaseFiles":"rf1"}"""), patches())
        assertTrue(now().autoShip); assertNull(w.state.value.autoAsk); assertNull(w.state.value.autoNotice); assertFalse(w.state.value.autoBusy)
    }

    @Test fun `a question that is closed sends nothing`() = runBlocking {
        val w = work(); w.askAutoShip(now().releaseFiles!!); assertTrue(w.state.value.autoAsk != null); w.closeAutoShip()
        assertNull(w.state.value.autoAsk); assertEquals(emptyList<String>(), patches())
    }

    @Test fun `switching it off is one tap and names no files`() = runBlocking {
        val w = work(auto = true); w.autoShip(false, "rf1")
        assertEquals(listOf("""{"autoShip":false}"""), patches()); assertFalse(now().autoShip); assertNull(w.state.value.autoAsk)
    }

    @Test fun `files that changed while the question was open are a new question, not a yes`() = runBlocking {
        val w = work(); w.askAutoShip(now().releaseFiles!!)
        // An agent changes a file, and the list hears of it, while the question is on screen.
        fake.autoShip("p1", false, "rf2"); repo.refresh(); assertEquals("rf2", now().releaseFiles!!.version)
        w.autoShip(true, w.state.value.autoAsk!!.files.version)
        assertEquals("the version that was shown, not the newer one", listOf("""{"autoShip":true,"releaseFiles":"rf1"}"""), patches())
        assertFalse(now().autoShip)
        assertEquals(AutoShipAsk(ReleaseFiles("rf2"), changed = true), w.state.value.autoAsk); assertNull(w.state.value.autoNotice)
        w.autoShip(true, w.state.value.autoAsk!!.files.version)
        assertTrue(now().autoShip); assertNull(w.state.value.autoAsk)
    }

    @Test fun `resume sends the version seen, and a file that changed again is named and asked about`() = runBlocking {
        val w = work(auto = true, version = "rf2", changed = listOf("release.sh")); assertTrue(now().autoShipPaused)
        fake.autoShip("p1", true, "rf3", listOf("release.sh", "Makefile"))
        w.autoShip(true, "rf2")
        assertTrue("still paused", now().autoShipPaused)
        assertEquals(AutoShipAsk(ReleaseFiles("rf3", listOf("release.sh", "Makefile")), resume = true, changed = true), w.state.value.autoAsk)
        w.autoShip(true, "rf3")
        assertEquals(listOf("""{"autoShip":true,"releaseFiles":"rf2"}""", """{"autoShip":true,"releaseFiles":"rf3"}"""), patches())
        assertTrue(now().autoShip); assertFalse(now().autoShipPaused); assertNull(w.state.value.autoAsk)
    }

    @Test fun `a yes without a version is never sent`() = runBlocking {
        val w = work(); w.autoShip(true, null); w.autoShip(true, "")
        assertEquals(emptyList<String>(), patches()); assertFalse(now().autoShip); assertFalse(w.state.value.autoBusy)
        assertTrue(w.state.value.autoNotice != null)
    }

    @Test fun `any other refusal is one line and the switch stays where it was`() = runBlocking {
        val w = work()
        fake.failNext("PATCH /api/projects/p1", 409, "conflict", "AGENTS.md in this project is a link, so it is not read.")
        w.autoShip(true, "rf1")
        assertEquals("AGENTS.md in this project is a link, so it is not read.", w.state.value.autoNotice); assertNull(w.state.value.autoAsk); assertFalse(now().autoShip); assertFalse(w.state.value.autoBusy)
        server.close()
        w.autoShip(true, "rf1")
        assertEquals("Couldn\u2019t turn on auto ship: no connection.", w.state.value.autoNotice); assertFalse(now().autoShip)
    }

    @Test fun `two taps are one request`() = runBlocking {
        val w = work(); fake.delays["PATCH /api/projects/p1"] = 400
        val first = async(Dispatchers.Default) { w.autoShip(true, "rf1") }
        eventually(what = "the switch is busy") { w.state.value.autoBusy }
        w.autoShip(true, "rf1"); first.await()
        assertEquals(1, patches().size)
    }

    @Test fun `what a pause says`() {
        fun line(vararg f: String) = ProjectLogic.autoShipPaused(p(auto = true, changed = f.toList()))
        assertNull(ProjectLogic.autoShipPaused(p(auto = true)))
        assertEquals("Auto ship is paused: release.sh changed", line("release.sh"))
        assertEquals("every file a Resume says yes to is named", "Auto ship is paused: AGENTS.md, Makefile and release.sh changed", line("AGENTS.md", "Makefile", "release.sh"))
    }

    @Test fun `what the question says`() {
        val first = AutoShipAsk(ReleaseFiles("rf1"))
        assertEquals("Turn on auto ship?", ProjectLogic.autoShipTitle(first))
        assertTrue(ProjectLogic.autoShipText(first).contains("AGENTS.md"))
        val named = AutoShipAsk(ReleaseFiles("rf2", listOf("release.sh", "Makefile")), resume = true, changed = true)
        assertEquals("Resume auto ship?", ProjectLogic.autoShipTitle(named))
        assertEquals("release.sh and Makefile changed since you looked. Read what changed before you say yes.", ProjectLogic.autoShipText(named))
        assertEquals("The release files changed since you looked. Read what changed before you say yes.", ProjectLogic.autoShipText(AutoShipAsk(ReleaseFiles("rf2"), changed = true)))
    }

    @Test fun `the list says a pause in the project's own line, never over something more urgent`() {
        fun line(state: String, detail: String? = null) = ProjectLogic.stateLine(p(auto = true, changed = listOf("release.sh"), state = state).copy(stateDetail = detail, stateSince = null))
        assertEquals("Auto ship paused", line("idle").text); assertEquals(Tone.Act, line("idle").tone)
        assertEquals("Needs you · checks failed", line("needs_you", "checks_failed").text); assertEquals("Working", line("working").text)
        assertEquals("Archived", ProjectLogic.stateLine(p(auto = true, changed = listOf("release.sh"), archived = true)).text)
    }

    @Test fun `the chat keeps only a running ship, and an older server's chat keeps both lines`() {
        fun after(status: String, state: String, detail: String?) = ProjectParse.project(fake.project("p1", "Soda tracker", state = state, detail = detail, files = 5, checks = "passed", ship = fake.shipRun("s1", "1.4.0", status, "Build it" to status)))!!
        val running = after("running", "working", null); val failed = after("failed", "needs_you", "ship_failed")
        val old = ServerFeatures(projects = true, ship = true)
        assertTrue(ChangesLogic.chatLine(running, on, null)); assertTrue(ChangesLogic.chatLine(running, old, null))
        assertFalse("the server says it in the chat", ChangesLogic.chatLine(failed, on, null))
        assertTrue(ChangesLogic.chatLine(failed, old, null)); assertFalse("seen on the page", ChangesLogic.chatLine(failed, old, "s1"))
    }
}
