package dev.dickey.hearth.data

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.model.Automation
import dev.dickey.hearth.model.Fact
import dev.dickey.hearth.model.Note
import dev.dickey.hearth.model.Skill
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.Tell
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.str
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Every repository call against the fake /api/brain. No real server. */
class BrainRepositoryTest {
    private val host = FakePiHost()
    private var token = host.token
    private lateinit var api: BrainApi

    @Before fun setUp() { host.start(); api = BrainApi(OkHttpClient()) { ServerConfig(host.address, token) } }
    @After fun tearDown() = host.stop()

    private fun memory() = ServerMemoryRepository(ServerBrainRepository(api, BrainCodecs.memory))
    private fun skills() = ServerSkillsRepository(ServerBrainRepository(api, BrainCodecs.skills))
    private fun automations() = ServerAutomationsRepository(ServerBrainRepository(api, BrainCodecs.automations))
    private fun knowledge() = ServerKnowledgeRepository(ServerBrainRepository(api, BrainCodecs.knowledge))

    @Test fun `memory lists what the server has and maps type and text`() = runBlocking {
        host.brain.seed("memory", "metric", "name" to "Metric", "description" to "Prefers metric", "body" to "Prefers metric units.", "type" to "preference")
        host.brain.seed("memory", "bins", "name" to "Bins", "description" to "Bin day is Thursday", "body" to "", "type" to "fact")
        val r = memory(); r.refresh()
        assertEquals(listOf("bins" to "Bin day is Thursday", "metric" to "Prefers metric units."), r.items.value.map { it.id to it.text })
        assertEquals("preference", r.items.value.first { it.id == "metric" }.group)
    }

    @Test fun `memory create derives the id, edit and delete go to that id`() = runBlocking {
        val r = memory()
        r.create(Fact("", "Allergic to penicillin"))
        val f = r.items.value.single()
        assertEquals("allergic-to-penicillin", f.id); assertEquals("Allergic to penicillin", f.text); assertEquals("fact", f.group)
        r.upsert(f.copy(text = "Allergic to penicillin and latex", description = ""))
        assertEquals("Allergic to penicillin and latex", r.items.value.single().text)
        assertEquals("Allergic to penicillin and latex", host.brain.items.getValue("memory").getValue(f.id).str("description"))
        r.remove(f.id)
        assertTrue(r.items.value.isEmpty()); assertTrue(host.brain.items.getValue("memory").isEmpty())
    }

    @Test fun `an empty list is not one that could not be read`() = runBlocking {
        val r = memory(); assertFalse(r.loaded.value); assertNull(r.problem.value)
        token = "wrong"; r.refresh()
        assertFalse(r.loaded.value); assertTrue(!r.problem.value.isNullOrBlank())
        token = host.token; r.refresh()
        assertTrue(r.loaded.value); assertNull(r.problem.value); assertNull(r.error.value); assertTrue(r.items.value.isEmpty())
        token = "wrong"; r.refresh(); assertTrue("what was loaded stays", r.loaded.value); assertNull(r.problem.value); assertTrue(!r.error.value.isNullOrBlank())
        r.reset(); assertFalse("another profile starts again", r.loaded.value)
    }

    @Test fun `a failed delete puts the row back`() = runBlocking {
        host.brain.seed("memory", "a", "name" to "A", "body" to "x")
        val r = memory(); r.refresh()
        host.brain.items.getValue("memory").clear() // gone on the server: 404
        r.remove("a")
        assertEquals(1, r.items.value.size); assertEquals("Not found", r.error.value)
    }

    @Test fun `skills toggle sends only the switch and keeps the rest`() = runBlocking {
        host.brain.seed("skills", "review", "name" to "Weekly review", "description" to "Summarizes", "body" to "Do it", "enabled" to true)
        val r = skills(); r.refresh()
        r.upsert(r.items.value.single().copy(enabled = false))
        val s = host.brain.items.getValue("skills").getValue("review")
        assertEquals("Do it", s.str("body")); assertFalse(r.items.value.single().enabled)
        r.create(Skill("", "Trip planner"))
        assertEquals(listOf("review", "trip-planner"), r.items.value.map { it.id }.sorted())
        r.remove("trip-planner"); assertEquals(1, r.items.value.size)
    }

    @Test fun `automations map schedule, when text, tell and failure`() = runBlocking {
        host.brain.seed("automations", "morning", "name" to "Morning check-in", "schedule" to "0 8 * * 1-5", "prompt" to "Say hi", "tell" to "problems", "enabled" to true, "lastStatus" to "error: boom")
        val r = automations(); r.refresh()
        val a = r.items.value.single()
        assertEquals("0 8 * * 1-5", a.schedule); assertEquals(Tell.OnlyProblems, a.tell); assertTrue(a.enabled); assertTrue(a.failed)
        r.upsert(a.copy(enabled = false, schedule = "30 7 * * *"))
        assertEquals("30 7 * * *", r.items.value.single().whenText) // the server computes the text
        r.create(Automation("", "Test", schedule = "0 8 * * *", prompt = "Test", enabled = false))
        assertEquals(2, r.items.value.size); assertFalse(r.items.value.first { it.id == "test" }.enabled)
        r.remove("test"); assertEquals(1, r.items.value.size)
    }

    @Test fun `a validation message from the server reaches the screen`() = runBlocking {
        val r = automations()
        r.create(Automation("", "No schedule", prompt = "x")) // blank schedule is not sent
        assertEquals("schedule must be a 5-field cron", r.error.value)
        assertTrue(r.items.value.isEmpty())
        r.dismissError(); assertNull(r.error.value)
    }

    @Test fun `knowledge notes round trip`() = runBlocking {
        val r = knowledge()
        r.create(Note("", "Wifi", "Home network", "SSID is in the router"))
        val n = r.items.value.single()
        assertEquals("wifi", n.id); assertEquals("SSID is in the router", n.body)
        r.upsert(n.copy(body = "changed")); assertEquals("changed", r.items.value.single().body)
        r.remove(n.id); assertTrue(r.items.value.isEmpty())
    }

    @Test fun `counts, log and undo`() = runBlocking {
        val r = memory(); r.create(Fact("", "One")); r.create(Fact("", "Two"))
        assertEquals(2, api.counts()["memory"])
        val changes = ChangesRepository(api); changes.refresh()
        assertEquals(2, changes.items.value.size)
        assertEquals("App", changes.items.value.first().author)
        assertNull(changes.undo(changes.items.value.first().commit))
        assertEquals(listOf(changes.items.value.first().commit), host.brain.reverted.toList())
        host.brain.revertConflict = true
        assertEquals("revert conflicts", changes.undo("c1"))
    }

    @Test fun `the target is sent as the session id`() = runBlocking {
        api.setTarget("s-42"); assertEquals("s-42", host.brain.target)
        api.setTarget(null); assertNull(host.brain.target)
    }

    @Test fun `a refused token and an unreachable server read as one short line`() = runBlocking {
        token = "wrong"
        val r = memory(); r.refresh()
        assertEquals("The token was refused", r.error.value)
        token = host.token; host.stop()
        r.refresh(); assertEquals("Offline", r.error.value)
    }
}
