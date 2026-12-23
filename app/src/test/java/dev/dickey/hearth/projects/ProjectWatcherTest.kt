package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ProjectsState
import dev.dickey.hearth.eventually
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.notify.Alerts
import dev.dickey.hearth.notify.ProjectNotes
import dev.dickey.hearth.notify.ProjectWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** Projects, finishing: Ship is long, so the phone says when it ends, when checks fail and when a download ends. Invented data. */
class ProjectWatcherTest {
    private val fake = FakeProjects()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun tearDown() { scope.cancel() }

    private fun p(ship: JsonObject? = null, checks: String = "passed", summary: String? = null, state: String = "idle", cloneFailed: String? = null, name: String = "Soda tracker", id: String = "p1"): Project =
        ProjectParse.project(fake.project(id, name, state = state, files = 5, checks = checks, checksSummary = summary, ship = ship, cloneFailed = cloneFailed, lastChatId = "c1"))!!
    private fun run(status: String, vararg steps: Pair<String, String>, id: String = "ship_1", version: String? = "1.4.0", message: String? = null) = fake.shipRun(id, version, status, *steps, message = message)
    private val going = p(run("running", "Save the changes" to "done", "Publish the release" to "running"))
    private fun note(before: Project?, now: Project) = ProjectNotes.notes(before?.let(ProjectNotes::seen), now).map { it.title to it.text }

    // ---- what is said

    @Test fun `a ship that finishes says the version and that every step finished`() {
        assertEquals(listOf("Soda tracker shipped 1.4.0" to "All 2 steps finished."), note(going, p(run("done", "Save the changes" to "done", "Publish the release" to "done"))))
        assertEquals(listOf("Soda tracker shipped" to "The one step finished."), note(going, p(run("done", "Publish" to "done", version = null))))
    }

    @Test fun `a ship that fails names the step, and is never called shipped`() {
        assertEquals(listOf("Soda tracker: shipping failed" to "Step 2 failed: Publish the release."), note(going, p(run("failed", "Save the changes" to "done", "Publish the release" to "failed"))))
        assertEquals(listOf("Soda tracker: shipping failed" to "The server restarted while shipping."), note(going, p(run("interrupted", "Save the changes" to "done", "Publish the release" to "running", message = "The server restarted while shipping."))))
        assertEquals("a status this app does not know is not good news", "Soda tracker: shipping failed", note(going, p(run("paused", "Save the changes" to "done"))).single().first)
    }

    @Test fun `a stopped ship says how far it got`() {
        assertEquals(listOf("Soda tracker: shipping stopped" to "Stopped after step 1 of 2."), note(going, p(run("stopped", "Save the changes" to "done", "Publish the release" to "pending"))))
    }

    @Test fun `checks that fail after running say what the server said`() {
        assertEquals(listOf("Soda tracker: checks failed" to "2 of 42 tests failed"), note(p(checks = "running"), p(checks = "failed", summary = "2 of 42 tests failed")))
        assertEquals(listOf("Soda tracker: checks failed" to "Checks failed."), note(p(checks = "running"), p(checks = "failed")))
        assertTrue("passing is quiet", note(p(checks = "running"), p(checks = "passed")).isEmpty())
        assertTrue("unknown is quiet and is never called passed", note(p(checks = "running"), p(checks = "unknown")).isEmpty())
    }

    @Test fun `a download that ends says so either way`() {
        assertEquals(listOf("Soda tracker is ready" to "The download finished."), note(p(state = "cloning"), p()))
        assertEquals(listOf("Soda tracker: download failed" to "The repo could not be read with this login."), note(p(state = "cloning"), p(cloneFailed = "The repo could not be read with this login.")))
    }

    @Test fun `only a change that was seen happening is told`() {
        assertTrue("first seen already finished", note(null, p(run("done", "Publish" to "done"))).isEmpty())
        assertTrue("still running", note(going, going).isEmpty())
        assertTrue("already failed before", note(p(checks = "failed"), p(checks = "failed")).isEmpty())
        assertTrue("it ended earlier", note(p(run("done", "Publish" to "done")), p(run("done", "Publish" to "done"))).isEmpty())
    }

    // ---- when it is said

    private class Notes : Alerts {
        val posted = Collections.synchronizedList(mutableListOf<String>())
        override fun done(sessionId: String, title: String, text: String) { posted += "done|$sessionId|$title" }
        override fun automation(sessionId: String, name: String, text: String) {}
        override fun approval(sessionId: String, approvalId: String, summary: String) {}
        override fun clearApproval(approvalId: String) {}
        override fun project(key: String, chatId: String?, title: String, text: String) { posted += "project|$key|$chatId|$title" }
    }
    private fun state(vararg ps: Project, profile: String = "personal") = ProjectsState(available = true, profile = profile, projects = ps.toList(), loaded = true)

    @Test fun `the phone is told once, even when the news arrives twice or out of order`() = runBlocking {
        val alerts = Notes(); val flow = MutableStateFlow(state(going))
        ProjectWatcher(flow, alerts, watching = { null }, allowed = { true }, scope = scope).start()
        delay(100)
        val done = p(run("done", "Save the changes" to "done", "Publish the release" to "done"))
        flow.value = state(done)
        eventually(what = "the shipped note") { alerts.posted.size == 1 }
        assertEquals("project|ship:p1|c1|Soda tracker shipped 1.4.0", alerts.posted.single())
        // A late "running" and then "done" again: nothing more is said.
        flow.value = state(going); delay(100); flow.value = state(done.copy(updatedAt = 5)); delay(200)
        assertEquals(1, alerts.posted.size)
        // The next ship is a new run: it is told.
        flow.value = state(p(run("running", "Publish" to "running", id = "ship_2", version = "1.5.0"))); delay(100)
        flow.value = state(p(run("failed", "Publish" to "failed", id = "ship_2", version = "1.5.0")))
        eventually(what = "the failed note") { alerts.posted.size == 2 }
        assertEquals("project|ship:p1|c1|Soda tracker: shipping failed", alerts.posted[1])
    }

    @Test fun `nothing is posted while the person is looking at that project, with notifications off, or for another profile's list`() = runBlocking {
        val alerts = Notes(); val flow = MutableStateFlow(state(going, p(checks = "running", id = "p2", name = "Garden cam")))
        var watching: String? = "p1"; var on = false
        ProjectWatcher(flow, alerts, watching = { watching }, allowed = { on }, scope = scope).start()
        delay(100)
        // Looking at p1 while it ships; p2's checks fail with notifications off.
        flow.value = state(p(run("done", "Publish" to "done")), p(checks = "failed", id = "p2", name = "Garden cam")); delay(200)
        assertTrue(alerts.posted.isEmpty())
        // Another profile's projects appear in end states: none of it was seen happening.
        watching = null; on = true
        flow.value = state(p(run("done", "Publish" to "done", id = "ship_9"), id = "w1", name = "Work site"), profile = "work"); delay(200)
        assertTrue(alerts.posted.isEmpty())
        // Checks failing in the background replace the chat's own notification.
        flow.value = state(p(checks = "running", id = "w1", name = "Work site"), profile = "work"); delay(100)
        flow.value = state(p(checks = "failed", summary = "1 of 9 tests failed", id = "w1", name = "Work site"), profile = "work")
        eventually(what = "the checks note") { alerts.posted.size == 1 }
        assertEquals("done|c1|Work site: checks failed", alerts.posted.single())
    }
}
