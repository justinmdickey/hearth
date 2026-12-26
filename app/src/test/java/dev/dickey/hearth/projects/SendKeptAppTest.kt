package dev.dickey.hearth.projects

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.chat.ChatViewModel
import dev.dickey.hearth.feature.chat.KeptSend
import dev.dickey.hearth.feature.chat.SendLedger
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
 * The message box and the kept messages together, with the app's own wiring against the in-process fake server: Send puts
 * the message on disk before the box empties, a message that arrived after all leaves the box after a restart, and a chat
 * that was closed still sends what waits in it. Invented data.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application: the real one would build its own container beside the one under test, on the same files.
@Config(sdk = [34], application = Application::class)
class SendKeptAppTest {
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
                    p.startsWith("/api/brain") || host.library.owns(request) -> base.dispatch(request)
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        host.session("c1", "Trip notes"); host.session("c7", "Shed list")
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

    @Test fun `Send puts the message on disk before the box empties, and the server's answer takes it off`() {
        host.storePrompts = true; host.promptDelayMs = 400
        connect()
        val vm = ChatViewModel(container, "c1")
        until("attached") { vm.controller.state.value.attached }
        vm.text("bring in the washing"); vm.send()
        assertEquals("", vm.composer.value.text)
        assertEquals("on disk the moment the box is empty", listOf("bring in the washing"), onDisk().map { it.text })
        assertEquals(host.address, onDisk().single().server)
        until("answered") { host.ran("c1") == listOf("bring in the washing") && onDisk().isEmpty() }
        vm.retire()
    }

    @Test fun `two quick taps on an answer send it once`() {
        host.storePrompts = true; host.promptDelayMs = 400
        connect()
        val vm = ChatViewModel(container, "c1")
        until("attached") { vm.controller.state.value.attached }
        vm.sendBlock("List them"); vm.sendBlock("List them")
        until("answered") { host.ran("c1").isNotEmpty() && onDisk().isEmpty() }
        Thread.sleep(900)
        assertEquals(listOf("List them"), host.ran("c1"))
        // The same answer to a later question is a new message.
        vm.sendBlock("List them"); until("it runs as well") { host.ran("c1").size == 2 }
        vm.retire()
    }

    @Test fun `a message that timed out and arrived after all leaves the box after a restart and is not sent twice`() {
        host.storePrompts = true; host.silentPrompts = true
        connect()
        val vm = ChatViewModel(container, "c1")
        vm.controller.sendTimeoutMs = 300
        until("attached") { vm.controller.state.value.attached }
        vm.text("feed the cat"); vm.send()
        until("no answer: it is back in the box") { vm.composer.value.text == "feed the cat" }
        assertEquals("it ran on the server all the same", listOf("feed the cat"), host.ran("c1"))
        until("the box is saved") { container.composerDisk.load("c1").text == "feed the cat" }
        // (The text is back in the box first; the copy on disk follows.)
        until("the copy is back in the box too") { onDisk().map { it.state to it.tried } == listOf(KeptSend.BOX to true) }
        // The app is closed and opened; the server restarted too and no longer knows the id.
        vm.retire(); container.composerCarry.clear()
        host.silentPrompts = false; host.forgetPromptIds()
        val again = ChatViewModel(container, "c1")
        assertEquals("feed the cat", again.composer.value.text)
        until("the conversation has it: the box lets go") { again.composer.value.text.isEmpty() }
        until("settled") { onDisk().isEmpty() }
        assertEquals(1, prompts("c1").size)
        // The same words on purpose, later: a new message.
        again.text("feed the cat"); again.send()
        until("it runs as a second message") { host.ran("c1") == listOf("feed the cat", "feed the cat") }
        again.retire()
    }

    @Test fun `what waits in a chat that was closed goes out on reconnect without opening it`() {
        host.storePrompts = true
        // No connection: two messages wait in c7, one in c1.
        val shed = ChatViewModel(container, "c7")
        shed.text("first, typed offline"); shed.send(); shed.text("second, typed offline"); shed.send()
        val trip = ChatViewModel(container, "c1")
        trip.text("and one for the trip"); trip.send()
        until("they are on disk") { onDisk().let { l -> l.size == 3 && l.all { it.state == KeptSend.QUEUE } } }
        // Each chat saves by itself: the order holds within one chat, not between two.
        assertEquals("each names its chat, in order", mapOf("c7" to listOf("first, typed offline", "second, typed offline"), "c1" to listOf("and one for the trip")), onDisk().groupBy({ it.chat }, { it.text }))
        // Both screens are gone (another chat was opened, or the app was restarted).
        shed.retire(); trip.retire()
        container.sendHub.start()
        connect()
        until("they ran, in order") { host.ran("c7") == listOf("first, typed offline", "second, typed offline") && host.ran("c1") == listOf("and one for the trip") }
        until("the disk lets go") { onDisk().isEmpty() }
        // Opening the chat later does not send them again, and does not list them as waiting.
        val later = ChatViewModel(container, "c7")
        until("attached") { later.controller.state.value.attached }
        assertTrue(later.composer.value.outbox.isEmpty())
        Thread.sleep(300)
        assertEquals(2, prompts("c7").size)
        later.retire()
    }

    @Test fun `what waits offline comes back into its chat after the app was closed`() {
        val first = ChatViewModel(container, "c7")
        first.text("typed offline"); first.send()
        until("on disk") { onDisk().map { it.text } == listOf("typed offline") }
        first.retire()
        val again = ChatViewModel(container, "c7")
        assertEquals(listOf("typed offline"), again.composer.value.outbox)
        assertEquals("under the id it had", onDisk().map { it.id }, again.composer.value.outboxIds)
        again.retire()
    }

    @Test fun `the first message of a new chat that was on its way when the app died is back in the box`() {
        container.sendLedger.put(KeptSend("m-1", "", "", host.address, text = "plan the garden", state = KeptSend.FLIGHT))
        val draft = ChatViewModel(container, "")
        assertEquals("plan the garden", draft.composer.value.text)
        assertTrue("the box holds it now", onDisk().isEmpty())
        until("the box is saved") { container.composerDisk.load("").text == "plan the garden" }
        draft.text("")
        until("the box is saved empty") { container.composerDisk.load("").text == "" }
        draft.retire()
        // One written for another server stays out of this one's box.
        container.sendLedger.put(KeptSend("m-2", "", "", "http://old.invalid", text = "for the old server", state = KeptSend.FLIGHT))
        val other = ChatViewModel(container, "")
        assertEquals("", other.composer.value.text)
        assertEquals(1, onDisk().size)
        other.retire()
    }
}
