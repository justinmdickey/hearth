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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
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
 * What an independent review of the kept messages found: two ways a message could still run twice, an age limit for
 * anything that goes out by itself, messages written for another address, write failures, files that cannot be read, and
 * a closed chat that was never asked again. In-process fake server; invented data.
 */
class SendReviewTest {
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

    // ---- 1: a Retry that arrived without an answer ----

    @Test fun `a Retry that got no answer but arrived is not run again by the next Retry`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "paint the fence", state = KeptSend.UNSENT, tried = true))
        val c = open(ledger); c.sendTimeoutMs = 300
        eventually(what = "it shows") { c.unsentRows() == listOf("paint the fence") }
        host.silentPrompts = true
        assertFalse("no answer in time", c.resendUnsent(c.state.value.transcript.unsent.single().n))
        eventually(what = "the server took it") { host.ran("s1") == listOf("paint the fence") }
        host.silentPrompts = false
        // The person taps Retry again, if a row is still there to tap.
        c.state.value.transcript.unsent.firstOrNull()?.let { c.resendUnsent(it.n) }
        delay(500)
        assertEquals("the server received it exactly once", listOf("paint the fence"), host.ran("s1"))
        assertEquals(1, prompts().size)
        eventually(what = "nothing is left") { c.unsentRows().isEmpty() && onDisk().isEmpty() }
        c.stop()
    }

    // ---- 2: the hub and a screen that opens meanwhile ----

    @Test fun `a chat opened while the hub is at work gets its message exactly once`() = runBlocking {
        host.storePrompts = true; host.attachDelayMs = 500
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "close the gate", state = KeptSend.FLIGHT))
        val hub = hub(ledger)
        connect(); eventually(what = "connected") { client.isConnected }
        val pass = scope.async { hub.flush() }
        delay(150)
        // The hub waits for its attach; the person opens the chat.
        val c = controller(ledger); c.start()
        pass.await()
        eventually(what = "it ran") { host.ran("s1") == listOf("close the gate") }
        eventually(what = "attached") { c.state.value.attached }
        delay(900)
        // Whatever row the screen drew: a tap on its Retry must not send a second copy.
        c.state.value.transcript.unsent.firstOrNull()?.let { c.resendUnsent(it.n) }
        delay(400)
        assertEquals("the server received it exactly once", listOf("close the gate"), host.ran("s1"))
        assertEquals(1, prompts().size)
        assertTrue("no row is left", c.unsentRows().isEmpty())
        c.stop()
    }

    @Test fun `Retry on a row whose message was sent meanwhile sends nothing`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "already there", state = KeptSend.UNSENT, tried = true))
        val c = open(ledger)
        eventually(what = "it shows") { c.unsentRows() == listOf("already there") }
        val n = c.state.value.transcript.unsent.single().n
        // Someone else settled it (the hub sent it, or it was found in the conversation).
        ledger.remove("m-1")
        // The screen may have let go of the row by itself already: then there is no row to retry, and the answer is false. Either is right.
        c.resendUnsent(n)
        delay(300)
        assertTrue("nothing went", prompts().isEmpty())
        assertTrue("no row is left", c.unsentRows().isEmpty())
        assertTrue("nothing is kept", onDisk().isEmpty())
        c.stop()
    }

    // ---- 3: nothing older than half an hour goes by itself ----

    @Test fun `a message typed more than half an hour ago does not go by itself, and Retry sends it`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "yesterday's idea", state = KeptSend.FLIGHT, at = old()))
        val c = open(ledger)
        eventually(what = "it shows as not sent") { c.unsentRows() == listOf("yesterday's idea") && ledger.get("m-1")?.state == KeptSend.UNSENT }
        delay(300)
        assertTrue("nothing went by itself", prompts().isEmpty())
        // The person decides.
        assertTrue(c.resendUnsent(c.state.value.transcript.unsent.single().n))
        assertEquals(listOf("yesterday's idea"), host.ran("s1"))
        eventually(what = "settled") { c.unsentRows().isEmpty() && onDisk().isEmpty() }
        c.stop()
    }

    @Test fun `a clock that went backwards makes a message too old to go by itself`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "from the future", state = KeptSend.FLIGHT, at = System.currentTimeMillis() + 10 * 60_000L))
        val c = open(ledger)
        eventually(what = "it shows as not sent") { c.unsentRows() == listOf("from the future") && ledger.get("m-1")?.state == KeptSend.UNSENT }
        delay(300)
        assertTrue(prompts().isEmpty())
        c.stop()
    }

    @Test fun `the hub does not send a waiting message that is too old - it becomes not sent`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s2", "s2", host.address, text = "stale", state = KeptSend.QUEUE, at = old()))
        ledger.put(KeptSend("m-2", "s2", "s2", host.address, text = "fresh", state = KeptSend.QUEUE))
        connect(); eventually(what = "connected") { client.isConnected }
        hub(ledger).flush()
        assertEquals("only the fresh one went", listOf("fresh"), host.ran("s2"))
        assertEquals(listOf("m-1" to KeptSend.UNSENT), ledger.all().map { it.id to it.state })
    }

    @Test fun `a message that went out long ago is still asked about - only the resend has an age`() = runBlocking {
        host.storePrompts = true; host.silentPrompts = true
        val c = open(SendLedger(dir)); c.sendTimeoutMs = 300
        val first = scope.async { c.send("taken long ago", id = "m-1") }
        eventually(what = "the server's copy of it") { c.state.value.transcript.items.any { it is UserItem && it.text == "taken long ago" && !it.key.startsWith("u:local:") } }
        assertFalse(first.await())
        // The app is closed while the second one is still on its way, however slow the machine is.
        c.sendTimeoutMs = 60_000
        host.silentPrompts = false; host.dropPrompts = true
        scope.launch { c.send("lost long ago", id = "m-2") }
        eventually(what = "both went out") { prompts().size == 2 && onDisk().count { it.tried } == 2 }
        kill()
        host.dropPrompts = false; host.forgetPromptIds()
        // Half an hour passes before the app is opened again.
        for (e in onDisk()) File(dir, e.id + ".send").writeText(KeptCodec.pack(e.copy(at = old())))
        val ledger = SendLedger(dir)
        val again = open(ledger)
        eventually(what = "the taken one is settled, the lost one is not sent again by itself") { ledger.all().map { it.id to it.state } == listOf("m-2" to KeptSend.UNSENT) }
        delay(300)
        assertEquals(listOf("taken long ago"), host.ran("s1"))
        assertEquals(listOf("lost long ago"), again.unsentRows())
        again.stop()
    }

    @Test fun `the hub sends nothing to a chat whose model was switched off`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s2", "s2", host.address, text = "wait for the model", state = KeptSend.QUEUE))
        connect(); eventually(what = "connected") { client.isConnected }
        hub(ledger, blocked = true).flush()
        delay(200)
        assertTrue(prompts().isEmpty())
        assertEquals("it still waits", listOf("m-1" to KeptSend.QUEUE), ledger.all().map { it.id to it.state })
    }

    // ---- 5: written for another address ----

    @Test fun `a message written for another address of this chat shows as not sent and goes only on Retry`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", "http://old.invalid", text = "typed at the old address", state = KeptSend.QUEUE))
        val c = open(ledger)
        eventually(what = "it shows as not sent") { c.unsentRows() == listOf("typed at the old address") }
        c.sendKept(queue = true); hub(ledger).flush()
        delay(300)
        assertTrue("never by itself", prompts().isEmpty())
        assertTrue(c.resendUnsent(c.state.value.transcript.unsent.single().n))
        assertEquals(listOf("typed at the old address"), host.ran("s1"))
        eventually(what = "settled") { c.unsentRows().isEmpty() && onDisk().isEmpty() }
        c.stop()
    }

    // ---- 6: sent again from the box, and nobody can know ----

    @Test fun `a message sent again from the box that cannot be settled shows as not sent`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "send the invoice", state = KeptSend.BOX, tried = true, after = "not-in-this-chat"))
        val c = open(ledger)
        delay(200)
        // The person taps Send on the text that came back: the screen keeps it, the box empties, the send asks first.
        assertTrue(c.keep("m-1", "send the invoice"))
        assertTrue(c.send("send the invoice", id = "m-1"))
        assertTrue("it is not sent blind", prompts().isEmpty())
        eventually(what = "it is somewhere the person sees it") { c.unsentRows() == listOf("send the invoice") }
        c.stop()
    }

    /**
     * The order that lost it from the screen, forced: the ledger says the message changed while its send still runs, another
     * thread looks what to show ("it is on its way: nothing"), the send ends and shows "Not sent", and only then that look is
     * written down. The chat asks for its server between the look and the writing: that is where the other thread is held.
     */
    @Test fun `a message that ends as not sent stays on the screen, whoever looked before the send had ended`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "send the invoice", state = KeptSend.BOX, tried = true, after = "not-in-this-chat"))
        val looked = java.util.concurrent.CountDownLatch(1)
        val sender = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "the-send") }
        val server = {
            if (ledger.get("m-1")?.state == KeptSend.UNSENT && ledger.isFlying("m-1")) {
                val by = Thread.currentThread().stackTrace.map { it.methodName }
                if (Thread.currentThread().name.startsWith("the-send")) { if ("showKept" !in by) looked.await(10, java.util.concurrent.TimeUnit.SECONDS) }
                else if ("showKept" in by && "foreign" in by) {
                    looked.countDown()
                    val end = System.currentTimeMillis() + 10_000
                    while (ledger.isFlying("m-1") && System.currentTimeMillis() < end) Thread.sleep(2)
                    Thread.sleep(300)
                }
            }
            host.address
        }
        connect()
        val c = ChatController("s1", client, sessions, cache, scope, sends = ChatSends(ledger, "s1", "s1", server)); c.start()
        eventually(what = "attached") { c.state.value.attached }
        kotlinx.coroutines.withContext(sender.asCoroutineDispatcher()) { assertTrue(c.keep("m-1", "send the invoice")); assertTrue(c.send("send the invoice", id = "m-1")) }
        assertEquals("the order was forced", 0L, looked.count)
        delay(800)
        assertEquals("it is where the person sees it", listOf("send the invoice"), c.unsentRows())
        c.stop(); sender.shutdown()
    }

    @Test fun `a message another sender leaves as not sent shows in the open chat`() = runBlocking {
        val ledger = SendLedger(dir); val c = open(ledger)
        ledger.fly("m-1"); ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "call the roofer", state = KeptSend.UNSENT))
        delay(300); assertTrue("not while it is on the wire", c.unsentRows().isEmpty())
        ledger.landed("m-1")
        eventually(what = "it shows") { c.unsentRows() == listOf("call the roofer") }
        c.stop()
    }

    // ---- 7: the phone cannot write ----

    @Test fun `a message that could not be written down is reported, not taken as kept`() = runBlocking {
        // Where the folder should be there is a file: nothing can be written into it.
        val ledger = SendLedger(tmp.newFile("not-a-folder"))
        val c = controller(ledger)
        assertFalse(c.keep("m-1", "important"))
        assertTrue(ledger.all().isEmpty())
    }

    // ---- 8: pictures beside the message, written once ----

    @Test fun `pictures are in their own file, written once, and read only when asked for`() = runBlocking {
        val ledger = SendLedger(dir)
        val picture = ImageData("aGVsbG8gd29ybGQ=", "image/jpeg")
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "look at this", images = listOf(picture), state = KeptSend.UNSENT))
        val small = File(dir, "m-1.send"); val pics = File(dir, "m-1.pics")
        assertTrue("the pictures have their own file", pics.exists())
        assertFalse("the small file does not carry them", small.readText().contains(picture.base64))
        assertTrue("nor does memory", ledger.all().single().images.isEmpty())
        pics.setLastModified(1_000_000)
        ledger.update("m-1") { it.copy(state = KeptSend.FLIGHT) }
        assertEquals("a change of state leaves the pictures alone", 1_000_000L, pics.lastModified())
        assertEquals(KeptSend.FLIGHT, SendLedger(dir).get("m-1")?.state)
        assertEquals("and they are all there when asked for", listOf(picture), SendLedger(dir).imagesNow("m-1"))
        ledger.remove("m-1")
        assertFalse(pics.exists()); assertFalse(small.exists())
    }

    // ---- 9: one write, with the state it ends in ----

    @Test fun `a waiting message the server refuses stays waiting`() = runBlocking {
        host.storePrompts = true; host.refusePrompts.set(1)
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s2", "s2", host.address, text = "try me later", state = KeptSend.QUEUE))
        connect(); eventually(what = "connected") { client.isConnected }
        hub(ledger).flush()
        assertEquals(listOf("m-1" to KeptSend.QUEUE), ledger.all().map { it.id to it.state })
        assertFalse(ledger.get("m-1")!!.tried)
    }

    // ---- 10: a closed chat is asked again; a chat that is gone ----

    @Test fun `a closed chat whose message got no answer is asked again while the connection holds`() = runBlocking {
        host.storePrompts = true; host.silentPrompts = true
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s2", "s2", host.address, text = "feed the hens", state = KeptSend.QUEUE))
        hub(ledger, waits = listOf(200, 400), timeoutMs = 300).start()
        connect()
        eventually(what = "it went and was taken") { host.ran("s2") == listOf("feed the hens") }
        eventually(10_000, what = "asked again without a reconnect, and settled") { ledger.all().isEmpty() }
        assertEquals("the server received it exactly once", 1, prompts().size)
    }

    @Test fun `messages for a chat the server says is gone for good are removed, and the person is told once`() = runBlocking {
        host.goneSessions.add("s2")
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s2", "s2", host.address, text = "for a deleted chat", state = KeptSend.QUEUE))
        connect(); eventually(what = "connected") { client.isConnected }
        // The session will not open, but nobody says the chat is gone: the message stays.
        val unsure = hub(ledger, gone = false); unsure.flush()
        assertEquals(1, ledger.all().size); assertNull(unsure.note.value)
        val sure = hub(ledger, gone = true); sure.flush()
        assertTrue(ledger.all().isEmpty()); assertTrue(onDisk().isEmpty())
        assertTrue("one line says so", !sure.note.value.isNullOrBlank())
    }

    // ---- 13: an id that has left stays gone ----

    @Test fun `an id that was settled is not brought back`() = runBlocking {
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "done already", state = KeptSend.FLIGHT))
        ledger.remove("m-1")
        val c = controller(ledger)
        c.keep("m-1", "done already")
        assertTrue(ledger.all().isEmpty()); assertTrue(onDisk().isEmpty())
    }

    // ---- 14: files that cannot be read ----

    @Test fun `an unreadable file is set aside unless it is empty or an unfinished write`() {
        val empty = File(dir, "a.send").also { it.writeText("") }
        val half = File(dir, "b.send.tmp").also { it.writeText("{\"id\":\"b\"") }
        val odd = File(dir, "c.send").also { it.writeText("{this is not a message") }
        File(dir, "d.send").writeText(KeptCodec.pack(KeptSend("d", "s1", "s1", "http://h.invalid", text = "fine", at = 5)))
        val ledger = SendLedger(dir)
        assertEquals(listOf("fine"), ledger.all().map { it.text })
        assertFalse("an empty file is nothing", empty.exists())
        assertFalse("an unfinished write is nothing", half.exists())
        assertFalse("it is never read as a message again", odd.exists())
        val aside = File(dir, "c.send.bad")
        assertTrue("but it is kept", aside.exists()); assertEquals("{this is not a message", aside.readText())
        assertEquals("and stays kept", "{this is not a message", SendLedger(dir).let { aside.readText() })
    }
}
