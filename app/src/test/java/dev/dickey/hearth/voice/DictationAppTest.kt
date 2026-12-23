package dev.dickey.hearth.voice

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.chat.ChatViewModel
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.str
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Dictation in the chat's box with the app's own wiring, a fake microphone and the in-process fake server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DictationAppTest {
    private val host = FakePiHost()
    private val fake = host.projects.also { it.enabled = true }
    private lateinit var container: AppContainer
    private val house = SttChoice.Model("house", "House", "This server")

    private object Mic : MicInput {
        override suspend fun record(onLevel: (Float) -> Unit, stopWhen: (Float, Long, Long) -> Boolean): ByteArray? = null
        override suspend fun stream(onPcm: (ByteArray, Int) -> Unit, onLevel: (Float) -> Unit) { onPcm(ByteArray(100), 100); awaitCancellation() }
    }

    @Before fun setUp() {
        fake.features["voiceModels"] = 1
        host.rest = { r ->
            val path = r.url.encodedPath
            when {
                r.headers["Upgrade"] != null || path == "/api/voice/models" -> null
                path == "/api/chats" && r.method == "GET" -> MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(buildJsonObject { put("chats", JsonArray(fake.chats)); put("unreadCount", 0) }.toString()).build()
                fake.owns(r) || path.startsWith("/api/brain") || host.library.owns(r) -> null
                else -> MockResponse.Builder().code(404).build()
            }
        }
        host.storePrompts = true
        host.start()
        host.acceptNext(4)
        host.session("c1", "Trip notes")
        fake.chat("c1", "Trip notes")
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        container.recorder = Mic
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what"); Thread.sleep(20) }
    }
    private fun connect(models: Boolean = true) {
        container.client.connect(ServerConfig(host.address, host.token))
        until("the server's features") { container.voiceModels() == models }
    }
    private fun box(vm: ChatViewModel) = vm.composer.value
    private fun partial(t: String) = """{"type":"partial","text":"$t"}"""

    /** Listening in c1, with "buy oat" heard so far and a server that holds its last words back. */
    private fun listening(typed: String = ""): ChatViewModel {
        host.sttScript = FakePiHost.SttScript(onStart = partial("buy oat"), holdDone = true)
        val vm = ChatViewModel(container, "c1")
        until("attached") { vm.controller.state.value.attached }
        vm.text(typed); vm.toggleDictation(typed.length)
        until("words") { box(vm).dict?.partial == "buy oat" }
        return vm
    }
    private val last = arrayOf("""{"type":"final","text":"Buy oat milk."}""", """{"type":"done","text":"Buy oat milk."}""")

    @Test fun `the model of the chat's profile is the one that listens`() {
        runBlocking { container.settings.setSttChoice(null, house) }
        connect(); val vm = listening()
        assertEquals("house", host.sttStarts.single().str("model"))
        vm.stopDictation(); until("working") { box(vm).dict?.status == "Transcribing" }
        host.sttAnswer(*last); until("the words") { box(vm).dict == null }
        assertEquals("Buy oat milk.", box(vm).text); assertNull(box(vm).notice)
        vm.retire()
    }

    @Test fun `an older server is dictated to as before, whatever was chosen`() {
        fake.features.remove("voiceModels")
        runBlocking { container.settings.setSttChoice(null, house) }
        connect(models = false); val vm = listening()
        assertFalse("model" in host.sttStarts.single()); assertEquals("Listening", box(vm).dict!!.status)
        host.sttFor = null; vm.stopDictation(); until("stop") { "stop" in host.sttFrames }
        assertEquals("Listening", box(vm).dict!!.status)
        host.sttAnswer(*last); until("the words") { box(vm).text == "Buy oat milk." }
        vm.retire()
    }

    @Test fun `Send while the last words are on their way waits for them`() {
        connect(); val vm = listening("Please")
        vm.stopDictation(); until("stop") { "stop" in host.sttFrames }
        vm.send(); Thread.sleep(300)
        assertTrue("nothing went without the words", host.ran("c1").isEmpty())
        host.sttAnswer(*last)
        until("sent") { host.ran("c1") == listOf("Please Buy oat milk.") }
        vm.retire()
    }

    @Test fun `Send after a dropped connection sends nothing by itself, the words are in the box with the reason`() {
        connect(); val vm = listening()
        vm.send(); until("stop") { "stop" in host.sttFrames }
        host.sttAnswer()          // closes without done
        until("over") { box(vm).dict == null }
        assertEquals("buy oat", box(vm).text); assertEquals("The connection dropped. What was heard so far is kept.", box(vm).notice)
        Thread.sleep(300); assertTrue(host.ran("c1").isEmpty())
        vm.retire()
    }

    @Test fun `a chat that is left while listening keeps the words, and the last ones follow`() {
        connect(); val vm = listening("Please")
        vm.retire()
        val next = ChatViewModel(container, "c1")
        assertEquals("Please buy oat", box(next).text)
        until("stop") { "stop" in host.sttFrames }
        host.sttAnswer(*last)
        until("the last words") { box(next).text == "Please Buy oat milk." }
        next.retire()
    }

    @Test fun `with no screen left the last words are on disk`() {
        connect(); val vm = listening("Please")
        vm.retire(); container.composerCarry.clear()
        until("stop") { "stop" in host.sttFrames }
        host.sttAnswer(*last)
        until("on disk") { container.composerDisk.load("c1").text == "Please Buy oat milk." }
    }

    @Test fun `what comes back into the box while listening is not lost to the words`() {
        connect(); val vm = listening()
        vm.text("came back")
        vm.stopDictation(); until("stop") { "stop" in host.sttFrames }
        host.sttAnswer(*last); until("the words") { box(vm).dict == null }
        assertEquals("came back Buy oat milk.", box(vm).text)
        vm.retire()
    }
}
