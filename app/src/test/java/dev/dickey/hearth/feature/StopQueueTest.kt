package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.chat.WaitingSend
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Stop while a message waits: the server sends it on as the next turn, and the app never draws a message as sent that was not.
 * With an older server, which dropped the queue at Stop, the message shows "Not sent" with Retry. In-process fake server; invented data.
 */
class StopQueueTest {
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

    private fun ev(json: String): JsonObject = parseObject(json)!!
    private fun userEntry(id: String, ts: Long, text: String) = ev("""{"type":"entry_appended","entry":{"type":"message","id":"$id","message":{"role":"user","timestamp":$ts,"content":[{"type":"text","text":"$text"}]}}}""")
    private fun queue(vararg texts: String) = ev("""{"type":"queue_update","steering":[${texts.joinToString(",") { "\"$it\"" }}],"followUp":[]}""")
    private fun ChatController.rows() = ChatLogic.rows(state.value.transcript, null, stale = state.value.stale)
    private fun ChatController.queuedRows() = rows().filterIsInstance<Row.Queued>().filter { it.index < ChatLogic.UNSENT_ROW }.map { it.text }
    private fun ChatController.unsentRows() = rows().filterIsInstance<Row.Queued>().filter { it.index >= ChatLogic.UNSENT_ROW }.map { it.text }
    private fun ChatController.sentTexts() = state.value.transcript.items.filterIsInstance<UserItem>().map { it.text }
    private fun prompts() = host.requestsOfType("pi.command").mapNotNull { it.obj("command") }.filter { it.str("type") == "prompt" }

    /** A chat with a live run and messages sent from here while it was busy. */
    private suspend fun busyWith(vararg texts: String, images: List<ImageData> = emptyList()): ChatController {
        client.connect(ServerConfig(host.address, host.token))
        val c = ChatController("s1", client, sessions, cache, scope); c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.pushEvent("s1", ev("""{"type":"agent_start"}"""))
        eventually(what = "running") { c.state.value.transcript.running }
        texts.forEach { assertTrue(c.send(it, images)) }
        host.pushEvent("s1", queue(*texts))
        eventually(what = "listed by the server") { c.state.value.transcript.queued.size == texts.size }
        return c
    }

    // ---- a server that sends the waiting messages on ----

    @Test fun `Stop keeps the waiting message in the queue row until the new run takes it, then it shows once`() = runBlocking {
        val c = busyWith("also check the gate")
        host.abortData = ev("""{"queueKept":1}""")
        c.stopRun()
        // Claude Code: the queue is still listed when the old run settles.
        host.pushEvent("s1", ev("""{"type":"agent_end","messages":[]}"""))
        host.pushEvent("s1", ev("""{"type":"agent_settled"}"""))
        eventually(what = "stopped") { !c.state.value.transcript.running }
        eventually(what = "the stop is noted") { c.rows().filterIsInstance<Row.Note>().any { it.text == "Stopped" } }
        assertEquals("still waiting, not drawn as sent", listOf("also check the gate"), c.queuedRows())
        assertFalse(c.sentTexts().contains("also check the gate"))
        // The next turn: the queue empties and the message arrives where the assistant got it.
        host.pushEvent("s1", queue())
        host.pushEvent("s1", ev("""{"type":"agent_start"}"""))
        host.pushEvent("s1", userEntry("e9", 1764579900000, "also check the gate"))
        eventually(what = "arrived") { c.sentTexts().count { it == "also check the gate" } == 1 }
        eventually(what = "running again") { c.state.value.transcript.running }
        assertTrue(c.queuedRows().isEmpty()); assertTrue(c.unsentRows().isEmpty())
        assertEquals("the app did not send it a second time", 1, prompts().size)
        c.stop()
    }

    @Test fun `the Hearth engine empties the queue before the stop settles - the message still is not drawn as sent before it arrives`() = runBlocking {
        val c = busyWith("first of two", "second of two")
        host.abortData = ev("""{"queueKept":2}""")
        // The server takes the messages out of its queue, stops the run, sends them on, and only then answers.
        host.abortDelayMs = 400
        val stop = scope.launch { c.stopRun() }
        eventually(what = "the abort was asked") { host.requestsOfType("pi.command").any { it.obj("command")?.str("type") == "abort" } }
        host.pushEvent("s1", queue())
        host.pushEvent("s1", ev("""{"type":"agent_settled"}"""))
        eventually(what = "stopped") { !c.state.value.transcript.running }
        assertTrue("nothing is drawn as sent", c.sentTexts().none { it.endsWith("of two") })
        assertEquals(listOf("first of two", "second of two"), c.queuedRows())
        host.pushEvent("s1", ev("""{"type":"agent_start"}"""))
        host.pushEvent("s1", userEntry("e9", 1764579900000, "first of two"))
        host.pushEvent("s1", queue("second of two"))
        stop.join()
        assertTrue(c.unsentRows().isEmpty())
        host.pushEvent("s1", userEntry("e10", 1764579901000, "second of two"))
        host.pushEvent("s1", queue())
        eventually(what = "both arrived, in order, and the queue row is gone") { c.sentTexts().takeLast(2) == listOf("first of two", "second of two") && c.queuedRows().isEmpty() }
        assertTrue(c.queuedRows().isEmpty()); assertTrue(c.unsentRows().isEmpty())
        c.stop()
    }

    // ---- an older server, which drops the queue at Stop ----

    @Test fun `an older server dropped the message at Stop - it shows Not sent, never as sent, and Retry sends it with its picture`() = runBlocking {
        val png = ImageData("aGVsbG8=", "image/png")
        val c = busyWith("also check the gate", images = listOf(png))
        // The old bridge: the queue is emptied, the abort is answered with no data, then the run settles.
        host.pushEvent("s1", queue())
        eventually(what = "queue emptied") { c.state.value.transcript.queued.isEmpty() }
        c.stopRun()
        host.pushEvent("s1", ev("""{"type":"agent_settled"}"""))
        eventually(what = "stopped") { !c.state.value.transcript.running }
        eventually(what = "marked not sent") { c.unsentRows() == listOf("also check the gate") }
        assertTrue(c.queuedRows().isEmpty())
        assertFalse("not drawn as an ordinary sent message", c.sentTexts().contains("also check the gate"))
        assertEquals(listOf(png), c.state.value.transcript.unsent.single().images)
        // Retry: sent as a new message, picture included, and the Not sent row goes.
        val n = c.state.value.transcript.unsent.single().n
        assertTrue(c.resendUnsent(n))
        assertTrue(c.unsentRows().isEmpty())
        eventually(what = "sent again") { prompts().size == 2 }
        val again = prompts().last()
        assertEquals("also check the gate", again.str("message"))
        // The server took the first one and then dropped it: the same id again would be answered as done and never run.
        assertTrue("a message dropped after it was taken goes again under a new id", !again.str("id").isNullOrBlank() && again.str("id") != prompts().first().str("id"))
        assertEquals(1, again.arr("images")?.size)
        assertEquals("a new run, not a steer", null, again.str("streamingBehavior"))
        assertEquals(1, c.sentTexts().count { it == "also check the gate" })
        c.stop()
    }

    @Test fun `an older server that settles before it answers the abort - the message is held, then Not sent`() = runBlocking {
        val c = busyWith("water the beds")
        host.abortDelayMs = 400
        host.pushEvent("s1", queue())
        eventually(what = "queue emptied") { c.state.value.transcript.queued.isEmpty() }
        val stop = scope.launch { c.stopRun() }
        eventually(what = "the abort was asked") { host.requestsOfType("pi.command").any { it.obj("command")?.str("type") == "abort" } }
        host.pushEvent("s1", ev("""{"type":"agent_settled"}"""))
        eventually(what = "stopped") { !c.state.value.transcript.running }
        assertFalse("not drawn as sent while the answer is out", c.sentTexts().contains("water the beds"))
        stop.join()
        assertEquals(listOf("water the beds"), c.unsentRows())
        assertFalse(c.sentTexts().contains("water the beds"))
        c.stop()
    }

    // ---- unchanged behaviour ----

    @Test fun `with nothing waiting Stop behaves as before`() = runBlocking {
        val c = busyWith()
        host.abortData = ev("""{"queueKept":0}""")
        c.stopRun()
        host.pushEvent("s1", ev("""{"type":"agent_settled"}"""))
        eventually(what = "stopped") { !c.state.value.transcript.running }
        eventually(what = "the stop is noted") { c.rows().filterIsInstance<Row.Note>().map { it.text } == listOf("Stopped") }
        assertTrue(c.queuedRows().isEmpty()); assertTrue(c.unsentRows().isEmpty())
        assertFalse(c.state.value.transcript.held)
        c.stop()
    }

    @Test fun `Clear, then Stop - the text went back to the composer and nothing is left waiting or unsent`() = runBlocking {
        val c = busyWith("never mind")
        host.clearData = ev("""{"steering":["never mind"],"followUp":[]}""")
        assertEquals("never mind", c.clearQueue()?.text)
        host.pushEvent("s1", queue())
        eventually(what = "queue emptied") { c.state.value.transcript.queued.isEmpty() }
        c.stopRun()
        host.pushEvent("s1", ev("""{"type":"agent_settled"}"""))
        eventually(what = "stopped") { !c.state.value.transcript.running }
        assertTrue(c.queuedRows().isEmpty()); assertTrue(c.unsentRows().isEmpty())
        assertFalse(c.sentTexts().contains("never mind"))
        c.stop()
    }

    @Test fun `a message that waits when a run ends by itself still becomes an ordinary echo, as before`() {
        val t = Transcript(running = true, waiting = listOf(WaitingSend(3, "late thought"))).settled()
        assertEquals(listOf("late thought"), t.items.filterIsInstance<UserItem>().map { it.text })
        assertTrue(t.waiting.isEmpty())
    }

    @Test fun `held - a settle keeps the waiting message in the queue row, and its entry clears it`() {
        var t = Transcript(running = true, waiting = listOf(WaitingSend(3, "late thought")), held = true).settled()
        assertTrue(t.items.isEmpty())
        assertEquals(listOf("late thought"), t.queueTexts())
        t = TranscriptReducer.applyEvent(t, userEntry("e1", 1764579900000, "late thought"))
        assertTrue(t.waiting.isEmpty())
        assertEquals(listOf("late thought"), t.items.filterIsInstance<UserItem>().map { it.text })
    }

    @Test fun `a message marked Not sent that turns up after all is shown once, as sent`() {
        var t = Transcript(unsent = listOf(WaitingSend(3, "late thought")))
        t = TranscriptReducer.applyEvent(t, userEntry("e1", 1764579900000, "late thought"))
        assertTrue(t.unsent.isEmpty())
        assertEquals(1, t.items.filterIsInstance<UserItem>().size)
    }
}
