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
 * A second review, the parts that need the app's own wiring: a queue the hub left to an opening screen, the move of the
 * 1.29.1 queues against a screen that opens at the same moment, and pictures without words that came back into the box.
 * In-process fake server; invented data.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application: the real one would build its own container beside the one under test, on the same files.
@Config(sdk = [34], application = Application::class)
class SendOpenScreenAppTest {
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

    // ---- W2: a screen that opens while already connected sends what waits ----

    @Test fun `a chat opened while connected sends what waits for it, without a reconnect`() {
        host.storePrompts = true
        connect(); until("connected") { container.client.isConnected }
        // The hub stood back because this screen was opening: the queue is the screen's now.
        container.sendLedger.put(KeptSend("m-1", "c1", "c1", host.address, text = "typed offline", state = KeptSend.QUEUE))
        val vm = ChatViewModel(container, "c1")
        until("it went") { host.ran("c1") == listOf("typed offline") }
        until("settled") { onDisk().isEmpty() && vm.composer.value.outbox.isEmpty() }
        assertEquals(listOf("m-1"), prompts("c1").map { it.obj("command")?.str("id") })
        vm.retire()
    }

    // ---- W3: a screen that opens before the 1.29.1 queues were moved ----

    @Test fun `a chat opened before the old queues were moved finds its queue in the store, with the age it had`() {
        host.storePrompts = true
        container.composerDisk.save("c1", "", listOf("typed last week"), listOf("m-1"))
        File(app.filesDir, "drafts/composer-c1.draft").let { assertTrue(it.isFile); assertTrue(it.setLastModified(old())) }
        val vm = ChatViewModel(container, "c1")
        assertEquals("it is in the store, as old as it is", listOf("m-1" to true), onDisk().map { it.id to (System.currentTimeMillis() - it.at > 30 * 60_000L) })
        assertTrue("and no longer beside the typed text", container.composerDisk.load("c1").outbox.isEmpty())
        connect()
        until("too old to go by itself: it shows as not sent") { unsent(vm) == listOf("typed last week") && vm.composer.value.outbox.isEmpty() }
        assertTrue(host.ran("c1").isEmpty())
        vm.retire()
    }

    // ---- W4: pictures without words that came back into the box ----

    @Test fun `pictures without words that came back into the box are still there when the chat is opened again`() {
        container.sendLedger.put(KeptSend("m-1", "c1", "c1", host.address, text = "", images = listOf(picture), state = KeptSend.BOX, tried = true))
        val vm = ChatViewModel(container, "c1")
        until("the pictures are back in the box") { vm.composer.value.attachments == listOf(picture) }
        assertEquals("the copy is kept", listOf("m-1"), onDisk().map { it.id })
        vm.retire()
    }
}
