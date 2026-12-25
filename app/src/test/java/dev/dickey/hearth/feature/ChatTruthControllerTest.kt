package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The controller side of "a long chat must not mislead": saved copies, the queue, Stop, the run clock. Against the in-process fake server; invented data. */
class ChatTruthControllerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var sessions: SessionsRepository
    private lateinit var cache: TranscriptCache

    @Before fun setUp() {
        host.start()
        host.session("s1", "Shed list")
        host.entries["s1"] = host.fixture("entries-search.json").toMutableList()
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        sessions = SessionsRepository(client, settings, scope)
        cache = TranscriptCache(tmp.newFolder("tc"))
        host.acceptNext(4)
    }

    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun connect() = client.connect(ServerConfig(host.address, host.token))
    private fun controller() = ChatController("s1", client, sessions, cache, scope)
    private fun ev(json: String): JsonObject = parseObject(json)!!
    private fun userEntry(id: String, ts: Long, text: String) = ev("""{"type":"entry_appended","entry":{"type":"message","id":"$id","message":{"role":"user","timestamp":$ts,"content":[{"type":"text","text":"$text"}]}}}""")
    private fun callEntry(id: String, ts: Long, call: String) = ev("""{"type":"entry_appended","entry":{"type":"message","id":"$id","message":{"role":"assistant","timestamp":$ts,"stopReason":"toolUse","content":[{"type":"toolCall","id":"$call","name":"bash","arguments":{"command":"ls"}}]}}}""")
    private fun ChatController.rows() = ChatLogic.rows(state.value.transcript, null, stale = state.value.stale)

    // ---- 1. saved copy ----

    @Test fun `before the server answers, the screen holds a saved copy that claims nothing`() = runBlocking {
        // A run was cut off mid-step: that is what the phone saved.
        cache.save("s1", host.fixture("entries-search.json") + listOf(callEntry("e5", 1764579700000, "c5").getValue("entry") as JsonObject))
        val c = controller(); c.start()   // not connected yet
        val s = c.state.value
        assertFalse(s.attached); assertTrue(s.stale)
        assertNotNull("when it was saved is known", s.savedAt)
        assertEquals("the unfinished step is not called stopped", StepStatus.Running, s.transcript.step("t:c5")!!.status)
        assertTrue("and nothing says the turn ended", c.rows().none { it is Row.Note })
        c.stop()
    }

    @Test fun `a dropped connection turns the chat back into a saved copy, and the next attach makes it current`() = runBlocking {
        connect()
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.attachDelayMs = 500   // long enough to see the gap
        host.closeAll()
        eventually(what = "known to be a copy") { !c.state.value.attached }
        eventually(what = "attached again") { c.state.value.attached }
        assertNull(c.state.value.errorCode)
        c.stop()
    }

    @Test fun `a chat the server no longer has says why`() = runBlocking {
        cache.save("s1", host.fixture("entries-search.json"))
        host.goneSessions.add("s1")
        connect()
        val c = controller(); c.start()
        eventually(what = "the attach failed") { c.state.value.failed }
        assertEquals("not_found", c.state.value.errorCode)
        assertFalse(c.state.value.attached)
        assertEquals("the copy is still on screen", 4, c.state.value.transcript.items.size)
        c.stop()
    }

    @Test fun `the copy is saved while a run goes on, not only when the chat opens`() = runBlocking {
        connect()
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        // The screen is current a moment before the copy of it is on disk.
        eventually(what = "saved on opening") { cache.load("s1").size == 4 }
        host.pushEvent("s1", ev("""{"type":"agent_start"}"""))
        repeat(20) { n -> host.pushEvent("s1", callEntry("x$n", 1764579800000 + n, "cx$n")) }
        eventually(what = "saved mid-run") { cache.load("s1").size == 24 }
        assertTrue("the run is still live", c.state.value.transcript.running)
        // And when the run ends, whatever came since.
        host.pushEvent("s1", callEntry("y1", 1764579900000, "cy1"))
        host.pushEvent("s1", ev("""{"type":"agent_settled"}"""))
        eventually(what = "saved on settle") { cache.load("s1").size == 25 }
        c.stop()
    }

    // ---- 3. the queue ----

    @Test fun `a message sent during a run shows once, then where it arrived`() = runBlocking {
        connect()
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.pushEvent("s1", ev("""{"type":"agent_start"}"""))
        eventually(what = "running") { c.state.value.transcript.running }
        assertTrue(c.send("also check the gate"))
        assertEquals("not echoed into the run", 0, c.state.value.transcript.items.count { it is UserItem && it.text == "also check the gate" })
        assertEquals(1, c.rows().count { it is Row.Queued })
        host.pushEvent("s1", ev("""{"type":"queue_update","steering":["also check the gate"],"followUp":[]}"""))
        eventually(what = "listed by the server") { c.state.value.transcript.queued.size == 1 }
        assertEquals("still one row", 1, c.rows().count { it is Row.Queued })
        host.pushEvent("s1", callEntry("e5", 1764579700000, "c5"))
        host.pushEvent("s1", userEntry("e6", 1764579701000, "also check the gate"))
        host.pushEvent("s1", ev("""{"type":"queue_update","steering":[],"followUp":[]}"""))
        eventually(what = "arrived") { c.state.value.transcript.items.lastOrNull()?.key == "u:1764579701000" }
        eventually(what = "queue empty") { c.rows().none { it is Row.Queued } }
        assertEquals(1, c.state.value.transcript.items.count { it is UserItem && it.text == "also check the gate" })
        c.stop()
    }

    @Test fun `Clear hands the queued text back, from the server's answer or from the row`() = runBlocking {
        connect()
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.pushEvent("s1", ev("""{"type":"agent_start"}"""))
        eventually(what = "running") { c.state.value.transcript.running }
        // An older server answers with no data: the text comes from what the row showed.
        assertTrue(c.send("water the beds"))
        assertEquals("water the beds", c.clearQueue()?.text)
        assertTrue(c.state.value.transcript.waiting.isEmpty())
        // The server hands the cleared queue back as the command's data.
        host.clearData = ev("""{"steering":["prune the hedge"],"followUp":["then the lawn"]}""")
        host.pushEvent("s1", ev("""{"type":"queue_update","steering":["prune the hedge"],"followUp":["then the lawn"]}"""))
        eventually(what = "listed") { c.state.value.transcript.queued.size == 2 }
        assertEquals("prune the hedge\n\nthen the lawn", c.clearQueue()?.text)
        c.stop()
    }

    @Test fun `a send that got no answer and arrived after all is reported, so it is not sent twice`() = runBlocking {
        connect()
        val c = controller(); c.sendTimeoutMs = 300; c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.silentPrompts = true
        val late = async { withTimeout(30_000) { c.lateSent.first() } }
        delay(50)
        assertFalse("no answer in time", c.send("feed the cat"))
        assertEquals("the echo is taken back", 0, c.state.value.transcript.items.count { it is UserItem && it.text == "feed the cat" })
        host.pushEvent("s1", userEntry("e9", 1764579950000, "feed the cat"))
        assertEquals("feed the cat", late.await())
        eventually(what = "shown once") { c.state.value.transcript.items.count { it is UserItem && it.text == "feed the cat" } == 1 }
        c.stop()
    }

    // ---- 4. the run ----

    @Test fun `Stop is written down as Stopped even when the server only settles`() = runBlocking {
        connect()
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.pushEvent("s1", ev("""{"type":"agent_start"}"""))
        host.pushEvent("s1", userEntry("e5", 1764579700000, "tidy the shed list"))
        host.pushEvent("s1", callEntry("e6", 1764579701000, "c6"))
        eventually(what = "the step") { c.state.value.transcript.step("t:c6") != null }
        c.stopRun()
        host.pushEvent("s1", ev("""{"type":"agent_settled"}"""))
        eventually(what = "settled") { !c.state.value.transcript.running }
        eventually(what = "the stop is noted") { c.rows().filterIsInstance<Row.Note>().map { it.text } == listOf("Stopped") }
        assertTrue(c.state.value.transcript.items.any { it is AssistantItem && it.stopMark })
        assertNull("the timer is gone", c.state.value.runSince)
        c.stop()
    }

    @Test fun `the timer counts from when the run began, and the server's status sets it right`() = runBlocking {
        host.attachStatus = "streaming"
        connect()
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        assertTrue(c.state.value.transcript.running)
        assertEquals("joined mid-run: from the person's last message", 1764579600000L, c.state.value.runSince)
        host.pushEvent("s1", host.fixture("events-claude-run.json")[1])
        eventually(what = "status") { c.state.value.runStatus != null }
        assertEquals("Running a command · 1 subagent", c.state.value.runStatus!!.line())
        val since = c.state.value.runSince!!
        assertTrue("372 s ago, give or take", kotlin.math.abs(System.currentTimeMillis() - 372_000L - since) < 30_000L)
        // A reconnect keeps the clock.
        host.attachDelayMs = 500
        host.closeAll()
        eventually(what = "copy") { !c.state.value.attached }
        eventually(what = "attached again") { c.state.value.attached }
        assertEquals(since, c.state.value.runSince)
        host.pushEvent("s1", ev("""{"type":"agent_settled"}"""))
        eventually(what = "over") { c.state.value.runSince == null && c.state.value.runStatus == null }
        c.stop()
    }

    // ---- 5. opening mid-answer ----

    @Test fun `text that was already streaming when the chat opened is marked as cut, and a new message is whole`() = runBlocking {
        host.attachStatus = "streaming"
        connect()
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.pushEvent("s1", ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"and the gate is shut."}}"""))
        eventually(what = "the tail") { c.state.value.transcript.items.any { it.key == "a:live:0" } }
        assertEquals("… and the gate is shut.", (c.state.value.transcript.items.last() as AssistantItem).text)
        host.pushEvent("s1", ev("""{"type":"message_end","message":{"role":"assistant","timestamp":1764579990000,"content":[{"type":"text","text":"The shed is locked and the gate is shut."}]}}"""))
        eventually(what = "the whole text") { (c.state.value.transcript.items.last() as? AssistantItem)?.text == "The shed is locked and the gate is shut." }
        host.pushEvent("s1", ev("""{"type":"message_start","message":{"role":"assistant","content":[{"type":"text","text":"Next, "}]}}"""))
        host.pushEvent("s1", ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"the lawn."}}"""))
        eventually(what = "seeded") { (c.state.value.transcript.items.last() as? AssistantItem)?.text == "Next, the lawn." }
        c.stop()
    }

    // ---- 6. the first send ----

    @Test fun `the first message sets no thinking level, so the profile's setting decides`() = runBlocking {
        connect()
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        assertTrue(c.send("hello"))
        val types = host.requestsOfType("pi.command").mapNotNull { (it["command"] as? JsonObject)?.get("type")?.toString()?.trim('"') }
        assertTrue("prompt" in types)
        assertFalse("set_thinking_level" in types)
        c.stop()
    }
}
