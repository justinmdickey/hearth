package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.diskNow
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.ChatSends
import dev.dickey.hearth.feature.chat.KeptCodec
import dev.dickey.hearth.feature.chat.KeptSend
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.SendCheck
import dev.dickey.hearth.feature.chat.SendCheck.Verdict
import dev.dickey.hearth.feature.chat.SendHub
import dev.dickey.hearth.feature.chat.SendLedger
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A second review of the kept messages: two quick taps on Retry, a message that went out being marked "Not sent" without
 * asking the server, and a chat whose screen started in the very moment the connection completed. In-process fake server;
 * invented data.
 */
class SendRetryTapTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var sessions: SessionsRepository
    private lateinit var cache: TranscriptCache
    private lateinit var dir: File
    private lateinit var cacheDir: File
    private var runs = 0

    @Before fun setUp() {
        host.start()
        host.session("s1", "Shed list")
        host.entries["s1"] = host.fixture("entries-search.json").toMutableList()
        host.session("s2", "Garden")
        host.acceptNext(8)
        cacheDir = tmp.newFolder("tc"); cache = TranscriptCache(cacheDir)
        dir = tmp.newFolder("outbox")
        boot()
    }

    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    /** A process: its own scope, socket and memory. The disk ([dir], [cache]) is all that carries over. */
    private fun boot() {
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p${++runs}.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        sessions = SessionsRepository(client, settings, scope)
    }
    /** Android kills the app: nothing is closed or saved, and nothing it still does reaches the next one's disk. */
    private fun kill() {
        dir = diskNow(dir, tmp.newFolder("outbox${runs + 1}")); cache = TranscriptCache(diskNow(cacheDir, tmp.newFolder("tc${runs + 1}")).also { cacheDir = it })
        scope.cancel(); client.disconnect(); scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); boot()
    }
    private fun connect() = client.connect(ServerConfig(host.address, host.token))

    private fun controller(ledger: SendLedger, chat: String = "s1", server: String? = null) =
        ChatController(chat, client, sessions, cache, scope, sends = ChatSends(ledger, chat, chat, { server ?: host.address }))
    private fun hub(ledger: SendLedger) = SendHub(ledger, client, sessions, scope, { host.address }, controller = { s, c -> ChatController(s, client, sessions, cache, scope, sends = ChatSends(ledger, c, s, { host.address })) })
    private suspend fun open(ledger: SendLedger): ChatController {
        connect()
        val c = controller(ledger); c.start()
        eventually(what = "attached") { c.state.value.attached }
        return c
    }
    private fun ChatController.rows() = ChatLogic.rows(state.value.transcript, null, stale = state.value.stale)
    private fun ChatController.unsentRows() = rows().filterIsInstance<Row.Queued>().filter { it.index >= ChatLogic.UNSENT_ROW }.map { it.text }
    private fun ChatController.sentTexts() = state.value.transcript.items.filterIsInstance<UserItem>().map { it.text }
    private fun prompts() = host.requestsOfType("pi.command").mapNotNull { it.obj("command") }.filter { it.str("type") == "prompt" }
    private fun ranIds() = host.promptsRun.mapNotNull { it.obj("command")?.str("id") }
    private fun onDisk() = SendLedger(dir, tidy = false).all()

    private fun old() = System.currentTimeMillis() - 31 * 60_000L
    private fun hub(ledger: SendLedger, blocked: Boolean = false, gone: Boolean = false, waits: List<Long> = listOf(60_000), timeoutMs: Long = 20_000) =
        SendHub(ledger, client, sessions, scope, { host.address }, blocked = { _, _ -> blocked }, gone = { gone }, waits = waits,
            controller = { s, c -> ChatController(s, client, sessions, cache, scope, sends = ChatSends(ledger, c, s, { host.address })).also { it.sendTimeoutMs = timeoutMs } })

    private val picture = ImageData("aGVsbG8gd29ybGQ=", "image/jpeg")
    private fun ChatController.row() = state.value.transcript.unsent.single().n

    // ---- B1: two taps on Retry ----

    @Test fun `two quick taps on Retry send a picture message once`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "what is this plant", images = listOf(picture), state = KeptSend.UNSENT))
        val c = open(ledger)
        eventually(what = "it shows") { c.unsentRows() == listOf("what is this plant") }
        val n = c.row()
        val taps = listOf(scope.async { c.resendUnsent(n) }, scope.async { c.resendUnsent(n) }).awaitAll()
        delay(400)
        assertEquals("the server received it exactly once", listOf("what is this plant"), host.ran("s1"))
        assertEquals(1, prompts().size)
        assertEquals("one tap sent it, the other did nothing", listOf(false, true), taps.sorted())
        eventually(what = "nothing is left") { c.unsentRows().isEmpty() && onDisk().isEmpty() }
        c.stop()
    }

    @Test fun `two quick taps on Retry send a message that was on its way once`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        val c = open(ledger)
        // It went out, nobody answered, and the conversation can no longer say whether it arrived.
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "paint the fence", state = KeptSend.FLIGHT, tried = true, after = "an-entry-that-is-gone"))
        eventually(what = "it shows") { c.unsentRows() == listOf("paint the fence") }
        val n = c.row()
        listOf(scope.async { c.resendUnsent(n) }, scope.async { c.resendUnsent(n) }).awaitAll()
        // A row may be there again (the server could not say): the person taps it, twice.
        c.state.value.transcript.unsent.firstOrNull()?.let { r -> listOf(scope.async { c.resendUnsent(r.n) }, scope.async { c.resendUnsent(r.n) }).awaitAll() }
        delay(400)
        assertEquals("the server received it exactly once", listOf("paint the fence"), host.ran("s1"))
        assertEquals(1, prompts().size)
        eventually(what = "nothing is left") { c.unsentRows().isEmpty() && onDisk().isEmpty() }
        c.stop()
    }

    @Test fun `Remove tapped while a Retry is at work does not undo it, and the message goes once`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        val c = open(ledger)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "order the hinges", state = KeptSend.FLIGHT, tried = true, after = "an-entry-that-is-gone"))
        eventually(what = "it shows") { c.unsentRows() == listOf("order the hinges") }
        val n = c.row()
        // The Retry asks the server first, and that takes a moment.
        host.attachDelayMs = 400
        val before = host.requestsOfType("sessions.attach").size
        val retry = scope.async { c.resendUnsent(n) }
        eventually(what = "the Retry is asking") { host.requestsOfType("sessions.attach").size > before }
        c.removeUnsent(n)
        retry.await()
        c.state.value.transcript.unsent.firstOrNull()?.let { c.resendUnsent(it.n) }
        delay(300)
        assertEquals("the Retry was first: it went, once", listOf("order the hinges"), host.ran("s1"))
        eventually(what = "nothing is left") { c.unsentRows().isEmpty() && onDisk().isEmpty() }
        c.stop()
    }

    @Test fun `Retry after Remove sends nothing`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "never mind", images = listOf(picture), state = KeptSend.UNSENT))
        val c = open(ledger)
        eventually(what = "it shows") { c.unsentRows() == listOf("never mind") }
        val n = c.row()
        c.removeUnsent(n)
        assertFalse(c.resendUnsent(n))
        delay(300)
        assertTrue(prompts().isEmpty()); assertTrue(onDisk().isEmpty()); assertTrue(c.unsentRows().isEmpty())
        c.stop()
    }

    // ---- W1: one that went out is never marked "Not sent" without asking ----

    @Test fun `the hub leaves a message that went out as it is when the chat will not open, however old`() = runBlocking {
        host.goneSessions.add("s2")
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s2", "s2", host.address, text = "went out an hour ago", state = KeptSend.FLIGHT, tried = true, at = old()))
        ledger.put(KeptSend("m-2", "s2", "s2", host.address, text = "never went", state = KeptSend.QUEUE, at = old()))
        connect(); eventually(what = "connected") { client.isConnected }
        hub(ledger, gone = false).flush()
        assertEquals("only the one that never went shows as not sent", listOf("m-1" to KeptSend.FLIGHT, "m-2" to KeptSend.UNSENT), ledger.all().map { it.id to it.state })
    }

    @Test fun `a waiting message that went out is not marked not sent for its age`() = runBlocking {
        val ledger = SendLedger(dir)
        val c = open(ledger)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "went out, no answer", state = KeptSend.QUEUE, tried = true, at = old()))
        ledger.put(KeptSend("m-2", "s1", "s1", host.address, text = "never went", state = KeptSend.QUEUE, at = old()))
        assertFalse("it must be asked about first", c.expire("m-1"))
        assertTrue(c.expire("m-2"))
        assertEquals(listOf("m-1" to KeptSend.QUEUE, "m-2" to KeptSend.UNSENT), ledger.all().map { it.id to it.state })
        c.stop()
    }

    @Test fun `a waiting message that went out and did not arrive is not sent by itself when it is too old`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        val c = open(ledger)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "went out, never arrived", state = KeptSend.QUEUE, tried = true, at = old()))
        // The open chat's queue takes its turn: the server is asked, says no, and the message is too old to go again unasked.
        assertTrue("it leaves the queue", c.send("went out, never arrived", id = "m-1", home = KeptSend.QUEUE, auto = true))
        assertEquals(listOf("m-1" to KeptSend.UNSENT), ledger.all().map { it.id to it.state })
        assertEquals(listOf("went out, never arrived"), c.unsentRows())
        assertTrue(prompts().isEmpty())
        c.stop()
    }

    // ---- W5: the connection completes in the moment the chat starts ----

    /** Holds back everything launched on it until [open], like a main thread that is busy drawing. */
    private class Held : CoroutineDispatcher() {
        private val waiting = ArrayList<Runnable>()
        private var open = false
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            val now = synchronized(this) { if (open) true else { waiting.add(block); false } }
            if (now) Dispatchers.Default.dispatch(context, block)
        }
        fun open() { val l = synchronized(this) { open = true; ArrayList(waiting).also { waiting.clear() } }; l.forEach { Dispatchers.Default.dispatch(Dispatchers.Default, it) } }
    }

    @Test fun `a chat that starts in the moment the connection completes still attaches`() = runBlocking {
        val held = Held()
        val slow = CoroutineScope(SupervisorJob() + held)
        val c = ChatController("s1", client, sessions, cache, slow, sends = ChatSends(SendLedger(dir), "s1", "s1", { host.address }))
        // Not connected yet when the chat starts; the connection completes before the chat's own coroutines get to run.
        c.start()
        connect(); eventually(what = "connected") { client.isConnected }
        delay(100)
        held.open()
        eventually(timeoutMs = 5_000, what = "the chat attached") { c.state.value.attached }
        c.stop(); slow.cancel()
    }
}
