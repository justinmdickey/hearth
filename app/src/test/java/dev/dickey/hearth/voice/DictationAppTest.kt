package dev.dickey.hearth.voice

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.chat.ChatViewModel
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.parseObject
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
                r.headers["Upgrade"] != null || path.startsWith("/api/voice/") -> null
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

    // ---- a model that takes a finished recording

    private val gateway = SttChoice.Model("gw:some-asr", "Some ASR", "Gateway", live = false)
    private fun recording(typed: String = ""): ChatViewModel {
        fake.features["voiceTranscribe"] = 1
        container.recorder = object : MicInput {
            override suspend fun record(onLevel: (Float) -> Unit, stopWhen: (Float, Long, Long) -> Boolean): ByteArray? = null
            override suspend fun stream(onPcm: (ByteArray, Int) -> Unit, onLevel: (Float) -> Unit) { onPcm(ByteArray(32_000), 32_000); awaitCancellation() }
        }
        runBlocking { container.settings.setSttChoice(null, gateway) }
        connect()
        until("recordings") { container.projects.state.value.features.voiceTranscribe }
        val vm = ChatViewModel(container, "c1")
        until("attached") { vm.controller.state.value.attached }
        speak(vm, typed); return vm
    }
    private fun speak(vm: ChatViewModel, typed: String) {
        vm.text(typed); vm.toggleDictation(typed.length)
        until("listening") { box(vm).dict?.status == "Listening, words come after you stop" }; Thread.sleep(100)
    }

    @Test fun `a provider's model gets the recording when the person stops`() {
        val vm = recording("Please")
        vm.stopDictation(); until("the words") { box(vm).text == "Please Buy oat milk." }
        assertEquals(FakePiHost.SentRecording("personal", "gw:some-asr", 32_044), host.recordingsSent.single()); assertTrue(host.sttStarts.isEmpty())
        assertNull(box(vm).recordings); assertNull(box(vm).notice)
        vm.retire()
    }

    @Test fun `a recording that got no text waits, is not sent as a message, and Try again brings the words`() {
        host.transcribe = { Triple(409, "unreachable", "Gateway isn't answering.") }
        val vm = recording("Please")
        vm.send(); until("the reason") { box(vm).recordings?.why == "Gateway isn't answering." }
        until("over") { box(vm).dict == null }
        assertNull("said once", box(vm).notice); assertEquals("Please", box(vm).text); Thread.sleep(200); assertTrue(host.ran("c1").isEmpty())
        // Still there for the next screen, and for the next start of the app.
        vm.retire(); val next = ChatViewModel(container, "c1"); until("waiting") { box(next).recordings?.count == 1 }
        assertEquals(1, Recordings(java.io.File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "recordings")).waiting.value["c1"]?.count)
        host.transcribe = { "Buy oat milk." }
        next.retryRecordings(); until("the words") { box(next).text == "Please Buy oat milk." }; until("let go") { box(next).recordings == null && box(next).quiet == null }
        next.retire()
    }

    @Test fun `Try again uses what is chosen now, and Delete lets go`() {
        host.transcribe = { Triple(409, "model_refused", "It can't write that down.") }
        val vm = recording(); vm.stopDictation(); until("waiting") { box(vm).recordings != null && box(vm).dict == null }
        runBlocking { container.settings.setSttChoice(null, house) }
        host.sttScript = FakePiHost.SttScript(onStart = partial("buy"), holdDone = true)
        vm.retryRecordings(); until("told to the live model") { host.sttStarts.any { it.str("model") == "house" } && "stop" in host.sttFrames }
        host.sttAnswer(*last); until("the words") { box(vm).text == "Buy oat milk." }
        runBlocking { container.settings.setSttChoice(null, gateway) }
        speak(vm, ""); vm.stopDictation(); until("waiting again") { box(vm).recordings != null && box(vm).dict == null }
        vm.dropRecordings(); until("gone") { box(vm).recordings == null }
        vm.retire()
    }

    // ---- a recording goes where its chat goes

    private fun waits(chat: String) = container.recordings.waiting.value[chat]?.count ?: 0
    private fun created(id: String) {
        val rest = host.rest!!
        host.rest = { r -> if (r.url.encodedPath == "/api/chats" && r.method == "POST") MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(buildJsonObject { put("chat", buildJsonObject { put("id", id); put("title", "Shopping") }); put("draft", false) }.toString()).build() else rest(r) }
        host.session(id, "Shopping")
    }

    @Test fun `what was said in the new chat goes along when the chat starts`() {
        host.transcribe = { Triple(409, "unreachable", "Gateway isn't answering.") }; created("n1")
        val first = recording(); first.retire(); until("c1 is left") { waits("c1") == 1 }
        val vm = ChatViewModel(container, ""); speak(vm, "Make a list"); vm.stopDictation(); until("waiting") { waits("") == 1 && box(vm).dict == null }
        vm.send(); until("the chat") { container.sessions.current.value == "n1" }
        assertEquals("nothing stays where nobody looks", 0, waits("")); assertEquals(1, waits("n1")); assertEquals("another chat keeps its own", 1, waits("c1"))
        val next = ChatViewModel(container, "n1"); until("shown there") { box(next).recordings?.why == "Gateway isn't answering." }
        host.transcribe = { "Buy oat milk." }; next.retryRecordings(); until("the words") { box(next).text == "Buy oat milk." }
        vm.retire(); next.retire()
    }

    @Test fun `words that come after the new chat started go into it`() {
        host.transcribe = { Triple(409, "unreachable", "Gateway isn't answering.") }; created("n1")
        val first = recording(); first.cancelDictation(); first.retire()
        val vm = ChatViewModel(container, ""); speak(vm, "Make a list"); vm.stopDictation(); until("waiting") { waits("") == 1 && box(vm).dict == null }
        val hold = java.util.concurrent.CountDownLatch(1); host.transcribe = { hold.await(20, java.util.concurrent.TimeUnit.SECONDS); "Buy oat milk." }
        vm.retryRecordings(); until("asked again") { host.recordingsSent.size == 2 }
        vm.send(); until("the chat") { container.sessions.current.value == "n1" }
        hold.countDown()
        val next = ChatViewModel(container, "n1"); until("the words") { box(next).text == "Buy oat milk." }
        assertEquals("", box(vm).text); assertEquals(0, waits("n1") + waits(""))
        vm.retire(); next.retire()
    }

    @Test fun `a chat that goes on in another session has its recordings`() {
        host.transcribe = { Triple(409, "unreachable", "Gateway isn't answering.") }
        val vm = recording(); vm.stopDictation(); until("waiting") { waits("c1") == 1 }; vm.retire()
        host.session("c1-s2", "Trip notes")
        val next = ChatViewModel(container, "c1", "c1-s2"); until("shown there") { box(next).recordings?.count == 1 }
        next.retire()
    }

    @Test fun `disconnecting takes every recording along, another address does not`() {
        host.transcribe = { Triple(409, "unreachable", "Gateway isn't answering.") }
        val vm = recording(); vm.stopDictation(); until("waiting") { waits("c1") == 1 }; vm.retire()
        container.start()
        runBlocking { container.settings.saveServer(ServerConfig("http://new-name.example.com", host.token)) }; Thread.sleep(300); assertEquals("the same server may have a new address", 1, waits("c1"))
        runBlocking { container.settings.signOut() }; until("disconnected") { waits("c1") == 0 }
        assertTrue(java.io.File(ApplicationProvider.getApplicationContext<Application>().noBackupFilesDir, "recordings").listFiles()!!.none { it.name.endsWith(".pcm") })
    }

    @Test fun `a provider added for speech is on in the profile, and its models are there at once`() {
        fake.features["voiceTranscribe"] = 1; fake.features["profileAccess"] = 1
        fake.access["personal"] = fake.accessOf("personal", listOf(parseObject("""{"id":"box","name":"Box","enabled":false}""")!!))
        host.voiceModels = parseObject("""{"models":[{"id":"box:asr","label":"asr","provider":"Box","live":false,"transcribes":true}],"unknown":[],"unreachable":[]}""")
        connect(); until("access") { container.projects.state.value.features.profileAccess }
        runBlocking { container.addedForSpeech(dev.dickey.hearth.model.ProviderInfo("box", "Box", true, true, 1, "ok", null, null)) }
        assertTrue(container.providerAccess.state.value["personal"]!!.isOn("box"))
        assertEquals("Box", container.sttModels.added.value?.name); assertNull(container.sttModels.added.value?.problem); assertEquals("asr", container.sttModels.state.value.list!!.models.single().label)
    }
}
