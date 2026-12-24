package dev.dickey.hearth.projects

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.chat.ChatViewModel
import dev.dickey.hearth.feature.chat.KeptSend
import dev.dickey.hearth.feature.chat.Prepared
import dev.dickey.hearth.feature.chat.SendLedger
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * The review findings that need the app's own wiring (the message box, the new-chat screen, the files on disk) against the
 * in-process fake server. Invented data.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application: the real one would build its own container beside the one under test, on the same files.
@Config(sdk = [34], application = Application::class)
class SendReviewAppTest {
    private val host = FakePiHost()
    private lateinit var container: AppContainer
    private lateinit var app: Application

    @Before fun setUp() {
        host.start()
        host.acceptNext(6)   // queued on the fake's own dispatcher, before it is wrapped
        val base = host.server.dispatcher
        host.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath
                return when {
                    request.headers["Upgrade"] != null -> base.dispatch(request)
                    p == "/api/chats" && request.method == "GET" -> MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(buildJsonObject { put("chats", JsonArray(emptyList())); put("unreadCount", 0) }.toString()).build()
                    p == "/api/chats" && request.method == "POST" -> MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(buildJsonObject { put("chat", buildJsonObject { put("id", "n1"); put("title", "New chat") }); put("draft", true) }.toString()).build()
                    p.startsWith("/api/brain") || host.library.owns(request) -> base.dispatch(request)
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        host.session("c1", "Trip notes"); host.session("c7", "Shed list"); host.session("n1", "New chat")
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        container = AppContainer(app, PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
    }

    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun connect() = container.client.connect(ServerConfig(host.address, host.token))
    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what"); Thread.sleep(20) }
    }
    private fun prompts(session: String) = host.requestsOfType("pi.command").filter { it.str("sessionId") == session && it.obj("command")?.str("type") == "prompt" }
    /** What a new process would find. */
    private fun onDisk() = SendLedger(File(app.filesDir, "outbox"), tidy = false).all()

    private fun old() = System.currentTimeMillis() - 31 * 60_000L
    private val picture = ImageData("aGVsbG8gd29ybGQ=", "image/jpeg")
    private fun unsent(vm: ChatViewModel) = vm.controller.state.value.transcript.unsent.map { it.text }

    // ---- 4: the first message of a new chat, with a picture ----

    @Test fun `the first message of a new chat with a picture is on disk for the new chat before its screen exists`() {
        connect()
        val draft = ChatViewModel(container, "")
        draft.startChat("what is this plant", listOf(picture))
        until("the chat was made") { container.pendingFirst["n1"] != null && onDisk().none { it.chat.isEmpty() } }
        val kept = onDisk()
        assertEquals("written down for the new chat", listOf("n1"), kept.map { it.chat })
        assertEquals(listOf("what is this plant"), kept.map { it.text })
        assertEquals(listOf(picture), SendLedger(File(app.filesDir, "outbox")).imagesNow(kept.single().id))
        // The new chat's screen sends it, once, under that id.
        host.storePrompts = true
        val vm = ChatViewModel(container, "n1")
        until("it ran") { host.ran("n1") == listOf("what is this plant") }
        until("settled") { onDisk().isEmpty() }
        assertEquals(listOf(kept.single().id), prompts("n1").map { it.obj("command")?.str("id") })
        draft.retire(); vm.retire()
    }

    // ---- 7: the phone cannot write ----

    @Test fun `when the message cannot be written down it stays in the box with one line, and nothing is sent`() {
        connect()
        val vm = ChatViewModel(container, "c1")
        until("attached") { vm.controller.state.value.attached }
        // Where the folder should be there is a file now: nothing can be written.
        File(app.filesDir, "outbox").let { it.deleteRecursively(); it.writeText("x") }
        vm.text("do not lose me"); vm.send()
        assertEquals("do not lose me", vm.composer.value.text)
        assertEquals("Couldn\u2019t save the message", vm.composer.value.notice)
        Thread.sleep(300)
        assertTrue(prompts("c1").isEmpty())
        vm.retire()
    }

    // ---- 8: a picture is on disk before the box empties ----

    @Test fun `a message with a picture is on disk, picture beside it, when the box empties`() {
        host.storePrompts = true; host.promptDelayMs = 600
        connect()
        val vm = ChatViewModel(container, "c1")
        until("attached") { vm.controller.state.value.attached }
        vm.addImage(Prepared.Ok(picture)); vm.text("what is this"); vm.send()
        until("the box emptied") { vm.composer.value.text.isEmpty() && vm.composer.value.attachments.isEmpty() }
        val files = File(app.filesDir, "outbox").list().orEmpty().toList()
        assertEquals("the message and its pictures, each in a file", 1, files.count { it.endsWith(".pics") })
        assertEquals(1, files.count { it.endsWith(".send") })
        until("answered") { host.ran("c1") == listOf("what is this") && onDisk().isEmpty() }
        until("the pictures went with the message") { File(app.filesDir, "outbox").list().orEmpty().none { it.endsWith(".pics") } }   // removed right after the text
        vm.retire()
    }

    // ---- 3: the open chat's queue has the same age limit ----

    @Test fun `a waiting message that is too old leaves the open chat's queue as not sent`() {
        host.storePrompts = true
        container.sendLedger.put(KeptSend("m-1", "c1", "c1", host.address, text = "from last week", state = KeptSend.QUEUE, at = old()))
        container.sendLedger.put(KeptSend("m-2", "c1", "c1", host.address, text = "from just now", state = KeptSend.QUEUE))
        val vm = ChatViewModel(container, "c1")
        assertEquals(listOf("from last week", "from just now"), vm.composer.value.outbox)
        connect()
        until("the fresh one went") { host.ran("c1") == listOf("from just now") }
        until("the old one shows as not sent") { unsent(vm) == listOf("from last week") && vm.composer.value.outbox.isEmpty() }
        assertEquals(listOf("m-1" to KeptSend.UNSENT), container.sendLedger.all().map { it.id to it.state })
        assertEquals(1, prompts("c1").size)
        vm.retire()
    }

    // ---- 12: what was on its way goes before what waits ----

    @Test fun `the open chat settles what was on its way before it sends what waits`() {
        host.storePrompts = true; host.attachDelayMs = 300
        container.sendLedger.put(KeptSend("m-1", "c1", "c1", host.address, text = "sent first", state = KeptSend.FLIGHT))
        container.sendLedger.put(KeptSend("m-2", "c1", "c1", host.address, text = "typed later, offline", state = KeptSend.QUEUE))
        val vm = ChatViewModel(container, "c1")
        connect()
        until("both ran") { host.ran("c1").size == 2 }
        assertEquals(listOf("sent first", "typed later, offline"), host.ran("c1"))
        until("settled") { onDisk().isEmpty() }
        assertEquals(listOf("m-1", "m-2"), prompts("c1").map { it.obj("command")?.str("id") })
        vm.retire()
    }

    // ---- 15a: queues of 1.29.1 move at first start ----

    @Test fun `offline queues written by 1_29_1 move to the kept messages without opening their chats`() {
        container.composerDisk.save("c7", "half a thought", listOf("typed offline", "and another"), listOf("m-7", "m-8"))
        container.composerDisk.save("c1", "", listOf("one more"), listOf("m-1"))
        val moved = container.composerDisk.moveQueues(container.sendLedger, host.address, { it }, { null })
        assertEquals(3, moved)
        assertEquals(setOf("m-1" to "c1", "m-7" to "c7", "m-8" to "c7"), onDisk().map { it.id to it.chat }.toSet())
        assertTrue(onDisk().all { it.state == KeptSend.QUEUE && it.server == host.address })
        assertEquals("the typed text stays, the queue is no longer there", "half a thought" to emptyList<String>(), container.composerDisk.load("c7").let { it.text to it.outbox })
        assertEquals("a second start moves nothing twice", 0, container.composerDisk.moveQueues(container.sendLedger, host.address, { it }, { null }))
        // They go out on reconnect, in order, without a screen.
        host.storePrompts = true
        container.sendHub.start(); connect()
        until("they went") { host.ran("c7") == listOf("typed offline", "and another") && host.ran("c1") == listOf("one more") }
    }
}
