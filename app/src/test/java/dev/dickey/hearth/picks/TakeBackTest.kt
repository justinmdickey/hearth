package dev.dickey.hearth.picks

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.Cleared
import dev.dickey.hearth.feature.chat.ComposerLogic
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.SentFile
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Messages that wait are taken back into the message box: whole, with their pictures and files, and none is lost when the answer is. Invented data. */
class TakeBackTest {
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
    private val plan = SentFile("att_9", "Plan.pdf", 120_000, "application/pdf")
    private fun queue(vararg texts: String) = ev("""{"type":"queue_update","steering":[${texts.joinToString(",") { "\"$it\"" }}],"followUp":[]}""")
    private fun ChatController.rows() = ChatLogic.rows(state.value.transcript, null, stale = state.value.stale)
    private fun ChatController.queuedRows() = rows().filterIsInstance<Row.Queued>().filter { it.index < ChatLogic.UNSENT_ROW }.map { it.text }
    private fun ChatController.unsentRows() = rows().filterIsInstance<Row.Queued>().filter { it.index >= ChatLogic.UNSENT_ROW }.map { it.text }
    private fun ChatController.sentTexts() = state.value.transcript.items.filterIsInstance<UserItem>().map { it.text }
    private fun prompts() = host.requestsOfType("pi.command").mapNotNull { it.obj("command") }.filter { it.str("type") == "prompt" }

    /** A chat with a live run and messages sent from here while it was busy. */
    private suspend fun busyWith(vararg texts: String, images: List<ImageData> = emptyList(), listed: Array<out String> = texts): ChatController {
        client.connect(ServerConfig(host.address, host.token))
        val c = ChatController("s1", client, sessions, cache, scope); c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.pushEvent("s1", ev("""{"type":"agent_start"}"""))
        eventually(what = "running") { c.state.value.transcript.running }
        texts.forEach { assertTrue(c.send(it, images)) }
        host.pushEvent("s1", queue(*listed))
        eventually(what = "listed by the server") { c.state.value.transcript.queued.size == listed.size }
        return c
    }

    @Test fun `everything comes back - words, a picture, and files by their ids`() = runBlocking {
        val c = busyWith("Look at this")
        host.clearData = ev("""{"steering":["Look at this"],"followUp":["Plan.pdf"],"messages":[
            {"mode":"steer","text":"Look at this","attachments":[],"images":[{"type":"image","data":"QUJD","mimeType":"image/png"}],"mayBeRead":true},
            {"mode":"followUp","text":"","images":[],"attachments":[{"id":"att_9","name":"Plan.pdf","size":120000,"type":"application/pdf"}]}]}""")
        val got = c.clearQueue()!!
        assertEquals(Cleared("Look at this", listOf(ImageData("QUJD", "image/png"), ImageData.of(plan)), true), got)
        assertTrue(c.queuedRows().none { it == "Plan.pdf" })
        val box = ComposerLogic.takenBack(ComposerState(text = "and one more"), got)
        assertEquals("and one more\n\nLook at this", box.text); assertEquals(listOf(ImageData("QUJD", "image/png")), box.attachments)
        assertEquals(listOf(plan), box.files.map { it.sent }); assertTrue("there already: nothing to upload", box.files.all { it.ready && it.profile == null }); assertEquals("Claude may have read this already", box.notice)
        // Sent again it names the file, under a new command id.
        val before = prompts().map { it.str("id") }
        assertTrue(c.send(box.text, box.goes)); val p = prompts().last()
        assertEquals("""["att_9"]""", p.arr("attachments").toString()); assertTrue(p.str("id") !in before)
        c.stop()
    }

    @Test fun `a message the run took up in that moment does not come back`() = runBlocking {
        val c = busyWith("first", "second")
        host.clearData = ev("""{"steering":["second"],"followUp":[],"messages":[{"mode":"steer","text":"second","images":[],"attachments":[]}]}""")
        assertEquals(Cleared("second"), c.clearQueue()); c.stop()
    }

    @Test fun `a server that gives only text back - pictures and files come from this phone`() = runBlocking {
        val c = busyWith("", images = listOf(ImageData("QUJD", "image/png"), ImageData.of(plan)), listed = arrayOf("Plan.pdf"))
        assertEquals("one row for it, by the file's name", listOf("Plan.pdf"), c.queuedRows())
        host.clearData = ev("""{"steering":["Plan.pdf"],"followUp":[]}""")
        assertEquals(Cleared("", listOf(ImageData("QUJD", "image/png"), ImageData.of(plan))), c.clearQueue()); c.stop()
    }

    @Test fun `the connection breaks before the answer - what is gone from the queue shows as not sent`() = runBlocking {
        val c = busyWith("first", "second"); host.attachStatus = "streaming"; host.queued["s1"] = java.util.concurrent.CopyOnWriteArrayList(listOf("second"))
        host.cutOnClear = true
        assertEquals(null, c.clearQueue())
        eventually(what = "back, and told apart") { c.unsentRows() == listOf("first") && c.queuedRows() == listOf("second") }
        assertTrue("never drawn as sent", "first" !in c.sentTexts()); c.stop()
    }

    @Test fun `it broke and the server had not taken them back - they wait as before`() = runBlocking {
        val c = busyWith("first"); host.attachStatus = "streaming"; host.queued["s1"] = java.util.concurrent.CopyOnWriteArrayList(listOf("first")); val n = host.requestsOfType("sessions.attach").size
        host.cutOnClear = true; c.clearQueue()
        eventually(what = "attached again") { host.requestsOfType("sessions.attach").size > n && c.state.value.attached }
        assertEquals(listOf("first"), c.queuedRows()); assertTrue(c.unsentRows().isEmpty()); c.stop()
    }
}
