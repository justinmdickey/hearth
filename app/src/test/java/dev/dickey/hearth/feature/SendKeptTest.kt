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
 * A message the person sent is never lost and never run twice: it is on the phone's disk from Send until the server has
 * answered, it is settled against the conversation after the app was killed, and the messages of chats nobody has open go
 * out when the connection is back. In-process fake server; invented data.
 */
class SendKeptTest {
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

    // ---- fault 1: only in memory between Send and the answer ----

    @Test fun `a message the server never got is on disk and goes out again after the app was killed`() = runBlocking {
        host.storePrompts = true; host.dropPrompts = true
        val c = open(SendLedger(dir))
        scope.launch { c.send("water the plants", id = "m-1") }
        eventually(what = "it went out") { prompts().size == 1 }
        eventually(what = "it is on disk") { onDisk().map { it.text } == listOf("water the plants") }
        assertEquals(host.address, onDisk().single().server); assertEquals("s1", onDisk().single().chat)
        kill()
        host.dropPrompts = false
        val ledger = SendLedger(dir)
        val again = open(ledger)
        eventually(what = "it ran") { host.ran("s1") == listOf("water the plants") }
        assertEquals("under the id it always had", listOf("m-1"), ranIds())
        eventually(what = "the disk lets go once the server answered") { ledger.all().isEmpty() && onDisk().isEmpty() }
        eventually(what = "it shows once, as sent") { again.sentTexts().count { it == "water the plants" } == 1 && again.unsentRows().isEmpty() }
        again.stop()
    }

    @Test fun `a picture stays with its kept message`() = runBlocking {
        host.storePrompts = true; host.dropPrompts = true
        val c = open(SendLedger(dir))
        val picture = ImageData("aGVsbG8=", "image/jpeg")
        scope.launch { c.send("what is this plant", listOf(picture), id = "m-1") }
        eventually(what = "it is on disk with its picture") { SendLedger(dir, tidy = false).let { it.all().singleOrNull()?.pics == 1 && it.imagesNow("m-1") == listOf(picture) } }
        kill()
        host.dropPrompts = false
        open(SendLedger(dir))
        eventually(what = "it ran") { host.ran("s1") == listOf("what is this plant") }
        assertEquals("the picture went with it", 1, host.promptsRun.single().obj("command")?.get("images")?.let { (it as kotlinx.serialization.json.JsonArray).size })
    }

    @Test fun `a message kept before it went anywhere goes out on the next start`() = runBlocking {
        host.storePrompts = true
        val c = controller(SendLedger(dir))
        // Send was tapped and the app died before the socket saw anything.
        c.keep("m-1", "order more seed", emptyList())
        assertEquals(listOf("order more seed"), onDisk().map { it.text })
        assertFalse(onDisk().single().tried)
        kill()
        open(SendLedger(dir))
        eventually(what = "it ran") { host.ran("s1") == listOf("order more seed") }
        eventually(what = "settled") { onDisk().isEmpty() }
    }

    // ---- fault 13: what was already sent is forgotten by a restart ----

    @Test fun `a message the server took without answering is not run again after a restart`() = runBlocking {
        host.storePrompts = true; host.silentPrompts = true
        val c = open(SendLedger(dir))
        c.sendTimeoutMs = 300
        assertFalse("no answer in time", c.send("feed the cat", id = "m-1"))
        kill()
        // The server restarted too: it no longer knows the id. Only the conversation can say.
        host.silentPrompts = false; host.forgetPromptIds()
        val ledger = SendLedger(dir)
        val again = open(ledger)
        assertTrue("the same message, sent again, is already there", again.send("feed the cat", id = "m-1"))
        assertEquals("it ran once", listOf("feed the cat"), host.ran("s1"))
        eventually(what = "settled") { ledger.all().isEmpty() }
        assertEquals(1, again.sentTexts().count { it == "feed the cat" })
        again.stop()
    }

    @Test fun `a message that was taken and one that was not are told apart after a restart`() = runBlocking {
        host.storePrompts = true; host.silentPrompts = true
        val c = open(SendLedger(dir))
        scope.launch { c.send("taken one", id = "m-1") }
        eventually(what = "the first was taken") { host.ran("s1") == listOf("taken one") }
        host.silentPrompts = false; host.dropPrompts = true
        scope.launch { c.send("lost one", id = "m-2") }
        eventually(what = "both went out") { prompts().size == 2 && onDisk().count { it.tried } == 2 }
        kill()
        host.dropPrompts = false; host.forgetPromptIds()
        val ledger = SendLedger(dir)
        val again = open(ledger)
        eventually(what = "only the lost one goes again") { host.ran("s1") == listOf("taken one", "lost one") }
        eventually(what = "settled") { ledger.all().isEmpty() }
        delay(300)
        assertEquals(listOf("taken one", "lost one"), host.ran("s1"))
        eventually(what = "both shown once") { again.sentTexts().takeLast(2) == listOf("taken one", "lost one") }
        again.stop()
    }

    @Test fun `the same words twice are not taken for one message after a restart`() = runBlocking {
        host.storePrompts = true; host.strictBusy = true
        val c = open(SendLedger(dir))
        assertTrue(c.send("start something long"))
        eventually(what = "running") { c.state.value.transcript.running }
        assertTrue(c.send("again", id = "m-1"))
        eventually(what = "the first waits behind the run") { host.queued["s1"]?.toList() == listOf("again") }
        // The second never reaches the server, and the app dies before it can know.
        host.dropPrompts = true
        scope.launch { c.send("again", id = "m-2") }
        eventually(what = "the second went out, knowing one with the same words was ahead of it") { onDisk().singleOrNull()?.let { it.id == "m-2" && it.tried && it.ahead == 1 } == true }
        kill()
        host.dropPrompts = false
        val ledger = SendLedger(dir)
        val again = open(ledger)
        eventually(what = "it shows as not sent") { again.unsentRows() == listOf("again") }
        // The run ends and the first is stored. One stored copy says nothing about the second.
        host.endRun("s1")
        eventually(what = "the first is stored") { again.sentTexts().count { it == "again" } == 1 }
        delay(200)
        assertEquals("the second is still there, as not sent", listOf("again"), again.unsentRows())
        assertEquals("and was not sent again by guess", listOf("start something long", "again"), host.ran("s1"))
        assertEquals(KeptSend.UNSENT, ledger.get("m-2")?.state)
        assertEquals("and it is still on disk", listOf("again"), onDisk().map { it.text })
        // Send again: now it runs, once.
        assertTrue(again.resendUnsent(again.state.value.transcript.unsent.single().n))
        eventually(what = "both are stored") { again.sentTexts().count { it == "again" } == 2 }
        assertTrue(again.unsentRows().isEmpty())
        assertEquals(3, host.promptsRun.size)
        eventually(what = "settled") { onDisk().isEmpty() }
        again.stop()
    }

    @Test fun `a message shown as not sent can be let go`() = runBlocking {
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-1", "s1", "s1", host.address, text = "never mind this", state = KeptSend.UNSENT, tried = true))
        val c = open(ledger)
        eventually(what = "it shows") { c.unsentRows() == listOf("never mind this") }
        c.removeUnsent(c.state.value.transcript.unsent.single().n)
        assertTrue(c.unsentRows().isEmpty()); assertTrue(onDisk().isEmpty())
        assertTrue(prompts().isEmpty())
        c.stop()
    }

    @Test fun `what the server refused is never sent again by itself`() = runBlocking {
        host.storePrompts = true; host.refusePrompts.set(1)
        val c = open(SendLedger(dir))
        assertFalse(c.send("too early", id = "m-1"))
        kill()
        val again = open(SendLedger(dir))
        delay(400)
        assertTrue("it is the box's to send", host.promptsRun.isEmpty())
        assertTrue(again.unsentRows().isEmpty())
        again.stop()
    }

    // ---- fault 4: a second quick message ----

    @Test fun `a second message sent before the first is answered joins the run and is not refused`() = runBlocking {
        host.storePrompts = true; host.strictBusy = true; host.promptDelayMs = 300
        connect()
        val c = ChatController("s1", client, sessions, cache, scope); c.start()
        eventually(what = "attached") { c.state.value.attached }
        val first = scope.async { c.send("one") }
        eventually(what = "the first is on the wire") { prompts().size == 1 }
        assertTrue("the second is taken too", c.send("two"))
        assertTrue(first.await())
        assertNull(prompts()[0].str("streamingBehavior"))
        assertEquals("it says how it joins, as any message sent during a run", "steer", prompts()[1].str("streamingBehavior"))
        assertEquals(listOf("one", "two"), host.ran("s1"))
        host.endRun("s1")
        eventually(what = "both arrive, in order, once") { c.sentTexts().takeLast(2) == listOf("one", "two") && c.sentTexts().count { it == "two" } == 1 }
        c.stop()
    }

    // ---- fault 2: waiting messages of chats that are not open ----

    @Test fun `messages waiting in chats nobody has open go out on reconnect, in order, each under its own id`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.setQueue("s2", "s2", host.address, "home", listOf("b1", "b2", "b3"), listOf("m-b1", "m-b2", "m-b3"))
        ledger.setQueue("s1", "s1", host.address, "home", listOf("a1"), listOf("m-a1"))
        hub(ledger).start()
        connect()
        eventually(what = "all four ran") { host.promptsRun.size == 4 }
        assertEquals(listOf("b1", "b2", "b3"), host.ran("s2")); assertEquals(listOf("a1"), host.ran("s1"))
        assertEquals(setOf("m-b1", "m-b2", "m-b3", "m-a1"), ranIds().toSet())
        eventually(what = "the disk lets go") { ledger.all().isEmpty() && onDisk().isEmpty() }
        // The connection drops and comes back: nothing goes twice.
        host.closeAll()
        eventually(what = "connected again") { host.connections.get() >= 2 && client.isConnected }
        delay(300)
        assertEquals(4, host.promptsRun.size)
    }

    @Test fun `a message written for another server stays where it is`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.setQueue("s1", "s1", "http://old.invalid", "home", listOf("for the old server"), listOf("m-1"))
        ledger.put(KeptSend("m-2", "s1", "s1", "http://old.invalid", text = "also for the old one", state = KeptSend.FLIGHT))
        hub(ledger).start()
        val c = open(ledger)
        c.sendKept(queue = true)
        delay(400)
        assertTrue("nothing went to this server", prompts().isEmpty())
        assertEquals("they show in their chat as not sent", listOf("for the old server", "also for the old one"), c.unsentRows())
        assertEquals("and nothing was thrown away", 2, onDisk().size)
        c.stop()
    }

    @Test fun `a chat with a screen is left to its screen`() = runBlocking {
        host.storePrompts = true
        val ledger = SendLedger(dir)
        ledger.setQueue("s1", "s1", host.address, null, listOf("typed offline"), listOf("m-1"))
        val c = controller(ledger); c.start()
        val hub = hub(ledger)
        connect()
        eventually(what = "attached") { c.state.value.attached }
        hub.flush()
        assertTrue("the hub does not send for an open chat", prompts().isEmpty())
        // The screen sends its own queue, under the same id.
        assertTrue(c.send("typed offline", id = "m-1"))
        assertEquals(listOf("m-1"), ranIds())
        assertTrue(ledger.hasLeft("m-1")); assertTrue(onDisk().isEmpty())
        c.stop()
    }

    @Test fun `a message that was on its way when the app died is settled on the next start without opening its chat`() = runBlocking {
        host.storePrompts = true; host.dropPrompts = true
        val c = open(SendLedger(dir))
        scope.launch { c.send("lock the shed", id = "m-1") }
        eventually(what = "on disk, gone out") { onDisk().singleOrNull()?.tried == true }
        kill()
        host.dropPrompts = false
        val ledger = SendLedger(dir)
        hub(ledger).start()
        connect()
        eventually(what = "it ran") { host.ran("s1") == listOf("lock the shed") }
        eventually(what = "settled") { ledger.all().isEmpty() }
    }

    @Test fun `unseen - a message the server took is not run again, and a doubt waits for the person`() = runBlocking {
        host.storePrompts = true; host.silentPrompts = true
        val c = open(SendLedger(dir))
        scope.launch { c.send("taken unseen", id = "m-1") }
        eventually(what = "taken, and on disk as gone out") { host.promptsRun.size == 1 && onDisk().singleOrNull()?.tried == true }
        kill()
        host.silentPrompts = false; host.forgetPromptIds()
        // Another one went out from a place the conversation no longer holds: nobody can say what became of it.
        val ledger = SendLedger(dir)
        ledger.put(KeptSend("m-2", "s1", "s1", host.address, text = "who knows", state = KeptSend.FLIGHT, tried = true, after = "an-entry-that-is-gone"))
        hub(ledger).start()
        connect()
        eventually(what = "the taken one is settled, the doubt is kept as not sent") { ledger.all().map { it.id to it.state } == listOf("m-2" to KeptSend.UNSENT) }
        delay(300)
        assertEquals("nothing ran again", listOf("taken unseen"), host.ran("s1"))
        // Opening the chat shows it, with a way to send it again.
        val again = controller(ledger); again.start()
        eventually(what = "shown as not sent") { again.state.value.attached && again.unsentRows() == listOf("who knows") }
        again.stop()
    }

    // ---- pure ----

    private fun kept(id: String, text: String, after: String? = "e1", ahead: Int = 0) = KeptSend(id, "c", "c", "srv", text = text, tried = true, after = after, ahead = ahead)

    @Test fun `the conversation says whether a message was taken`() {
        val none: (String?) -> List<String>? = { emptyList() }
        assertEquals(mapOf("a" to Verdict.NotTaken), SendCheck.verdicts(listOf(kept("a", "hi")), none, emptyList()))
        assertEquals(mapOf("a" to Verdict.Taken), SendCheck.verdicts(listOf(kept("a", "hi")), { listOf("other", " hi ") }, emptyList()))
        assertEquals("waiting behind the run is taken too", mapOf("a" to Verdict.Taken), SendCheck.verdicts(listOf(kept("a", "hi")), none, listOf("hi")))
        assertEquals("the place it was sent from is gone", mapOf("a" to Verdict.Unknown), SendCheck.verdicts(listOf(kept("a", "hi")), { null }, emptyList()))
    }

    @Test fun `the same words are counted, never matched alone`() {
        // One was on its way before ours; one is stored: it may be either.
        assertEquals(mapOf("b" to Verdict.Unknown), SendCheck.verdicts(listOf(kept("b", "ok", ahead = 1)), { listOf("ok") }, emptyList()))
        // Two are stored: the one ahead and ours.
        assertEquals(mapOf("b" to Verdict.Taken), SendCheck.verdicts(listOf(kept("b", "ok", ahead = 1)), { listOf("ok", "ok") }, emptyList()))
        // None is stored: ours is not there.
        assertEquals(mapOf("b" to Verdict.NotTaken), SendCheck.verdicts(listOf(kept("b", "ok", ahead = 1)), { emptyList() }, emptyList()))
        // Two of ours with the same words, one stored copy: it answers for one of them at most.
        val two = SendCheck.verdicts(listOf(kept("a", "ok"), kept("b", "ok")), { listOf("ok") }, emptyList())
        assertEquals(1, two.values.count { it == Verdict.Taken }); assertEquals(1, two.values.count { it != Verdict.Taken })
    }

    @Test fun `the ledger reads back what it wrote and ignores a broken file`() {
        val a = SendLedger(dir)
        val e = a.put(KeptSend("m-1", "chat-1", "sess-1", "http://one.invalid", "home", "a \"quoted\"\nline", listOf(ImageData("aGk=", "image/png")), KeptSend.QUEUE, tried = true, after = "e9", ahead = 2))!!
        File(dir, "junk.send").writeText("{not json")
        File(dir, "half.send").writeText("""{"id":"x"}""")
        assertEquals(listOf(e), SendLedger(dir).all())
        assertEquals(e, KeptCodec.unpack(KeptCodec.pack(e)))
        a.remove("m-1")
        assertTrue(SendLedger(dir).all().isEmpty())
        assertTrue(a.hasLeft("m-1"))
        // A message that left the queue is not put back by a screen that still lists it.
        a.setQueue("chat-1", "sess-1", "http://one.invalid", null, listOf("a \"quoted\"\nline", "new"), listOf("m-1", "m-2"))
        assertEquals(listOf("m-2"), a.all().map { it.id })
    }
}
