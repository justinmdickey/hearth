package dev.dickey.hearth.voice

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.eventually
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** No spoken word is lost: the socket stays until `done`, and whatever ends a dictation, what was heard so far is kept and the reason said. */
class DictationWordsTest {
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = OkHttpClient()
    private val gone = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Before fun up() { host.start() }
    @After fun down() { scope.cancel(); host.stop() }

    /** [frames] chunks, each filled with its own number; [lastWords]: one more chunk that is still in the phone when the recording is stopped. */
    private class Mic(val frames: Int, val lastWords: Boolean = false) : MicInput {
        override suspend fun record(onLevel: (Float) -> Unit, stopWhen: (Float, Long, Long) -> Boolean): ByteArray? = null
        override suspend fun stream(onPcm: (ByteArray, Int) -> Unit, onLevel: (Float) -> Unit) {
            repeat(frames) { i -> onPcm(ByteArray(100) { (i + 1).toByte() }, 100) }
            try { awaitCancellation() } catch (e: CancellationException) { if (lastWords) { Thread.sleep(150); onPcm(ByteArray(100) { 99 }, 100) }; throw e }
        }
    }
    private fun ws(model: String?) = WsSttConnector(http, model) { ServerConfig(host.address, host.token) }
    private fun dictation(mic: MicInput, model: String? = null, doneWaitMs: Long = 30_000) = Dictation(scope, mic, ChosenSttConnector(
        { if (model == null) SttChoice.Default else SttChoice.Model(model, "House") }, { true }, { error("no own address") }, { ws(it).open() }, { error("no recordings") }, { gone += it.label },
    ), doneWaitMs = doneWaitMs)

    private val ready = """{"type":"ready","model":"house"}"""

    @Test fun `a chosen model is named in start, a default is not`() = runBlocking {
        dictation(Mic(1), "house").also { it.start(); eventually { host.sttStarts.size == 1 }; it.cancel() }
        dictation(Mic(1)).also { it.start(); eventually { host.sttStarts.size == 2 }; it.cancel() }
        assertEquals("house", host.sttStarts[0].str("model")); assertFalse("model" in host.sttStarts[1])
    }

    @Test fun `it says connecting until the model is ready, and sends the audio meanwhile`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(script = mapOf(3 to ready))
        val d = dictation(Mic(2), "house"); d.start()
        eventually { host.sttFrames.count { it.startsWith("audio") } == 2 }
        assertEquals(DictPhase.Connecting, d.ui.value.state.phase); assertNull(d.ui.value.state.error)
        d.cancel()
        val e = dictation(Mic(3), "house"); e.start()
        eventually(what = "ready") { e.ui.value.state.phase == DictPhase.Live }
        e.cancel()
    }

    @Test fun `the last sound goes out before stop, and the last words are waited for and shown as they come`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(onStart = ready, script = mapOf(1 to """{"type":"partial","text":"turn on"}"""), holdDone = true)
        val d = dictation(Mic(1, lastWords = true), "house"); d.start()
        eventually { d.ui.value.state.partial == "turn on" }
        val end = async(Dispatchers.Default) { d.stop() }
        eventually(what = "stop") { "stop" in host.sttFrames }
        assertEquals("the chunk the mic still held came first", listOf("audio:100", "audio:100", "stop"), host.sttFrames.drop(1))
        assertFalse("still waiting for done", end.isCompleted)
        host.sttAnswer("""{"type":"final","text":"Turn on the porch light."}""", """{"type":"done","text":"Turn on the porch light."}""")
        assertEquals(DictState("Turn on the porch light.", done = true), end.await())
    }

    @Test fun `a model that stops in the middle leaves what it heard and says so, and the mic is off`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(onStart = ready, script = mapOf(1 to """{"type":"partial","text":"half a sent"}""",
            2 to """{"type":"error","code":"model_dropped","message":"House stopped answering. What it heard so far is kept.","fallback":false}"""))
        val d = dictation(Mic(2), "house"); d.start()
        eventually(what = "error") { d.ui.value.state.error != null }
        assertEquals("half a sent", d.ui.value.state.spoken)
        host.sttAnswer("""{"type":"done","text":"half a sent"}""")
        eventually(what = "over") { !d.ui.value.active }
        val end = d.stop()
        assertEquals("half a sent", end.settled); assertEquals("House stopped answering. What it heard so far is kept.", end.error)
        assertFalse("no stop after an error", "stop" in host.sttFrames)
    }

    @Test fun `a model that is down says so`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(onStart = """{"type":"error","code":"model_unavailable","message":"House isn't answering right now.","fallback":false}""", then = listOf("""{"type":"done","text":""}"""), closeWith = 1000)
        val d = dictation(Mic(1), "house"); d.start()
        eventually(what = "over") { !d.ui.value.active }
        assertEquals("House isn't answering right now.", d.stop().error)
        assertEquals("no other model takes over", 1, host.sttStarts.size); assertTrue(gone.isEmpty())
    }

    @Test fun `a failed model whose done never comes ends anyway`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(onStart = """{"type":"error","code":"model_dropped","fallback":false}""")
        val d = Dictation(scope, Mic(1), ws("house"), doneWaitMs = 30_000, endWaitMs = 100); d.start()
        eventually(what = "over") { !d.ui.value.active }
        assertEquals("The speech model stopped answering. What it heard so far is kept.", d.stop().error)
    }

    @Test fun `a start the server refuses ends at once although no done comes`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(onStart = """{"type":"error","code":"bad_request","message":"model is the id of a speech model.","fallback":false}""", closeWith = 1008)
        val d = dictation(Mic(1), "house"); d.start()
        eventually(what = "over") { !d.ui.value.active }
        assertEquals("model is the id of a speech model.", d.stop().error)
    }

    @Test fun `a server that closes without a word ends the dictation and keeps the words`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(onStart = """{"type":"partial","text":"buy oat milk"}""", closeWith = 1011)
        val d = dictation(Mic(1)); d.start()
        eventually(what = "over") { !d.ui.value.active }
        val end = d.stop()
        assertEquals("buy oat milk", end.settled); assertEquals("The connection dropped. What was heard so far is kept.", end.error)
    }

    @Test fun `a broken connection keeps the words and is not called unreachable`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(script = mapOf(1 to """{"type":"final","text":"Buy oat milk."}""", 2 to """{"type":"partial","text":"and"}"""), breakAt = 40)
        val mic = object : MicInput by Mic(0) {
            override suspend fun stream(onPcm: (ByteArray, Int) -> Unit, onLevel: (Float) -> Unit) { while (true) { onPcm(ByteArray(100), 100); kotlinx.coroutines.delay(20) } }
        }
        val d = dictation(mic); d.start()
        eventually(what = "over") { !d.ui.value.active }
        val end = d.stop()
        assertEquals("Buy oat milk. and", end.settled); assertEquals("The connection dropped. What was heard so far is kept.", end.error)
    }

    @Test fun `a server that never answers stop - the words stay and the person is told`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(onStart = """{"type":"partial","text":"buy oat milk"}""", holdDone = true)
        val d = dictation(Mic(1), doneWaitMs = 200); d.start()
        eventually { d.ui.value.state.partial.isNotEmpty() }
        val end = d.stop()
        assertEquals("buy oat milk", end.settled); assertEquals("The last words didn't arrive. What was heard so far is kept.", end.error)
    }

    @Test fun `the default going down mid-way keeps the shown words until the server sends its own`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(script = mapOf(1 to """{"type":"partial","text":"buy oat"}""", 2 to """{"type":"error","message":"I'll transcribe it all when you stop.","fallback":true}"""), holdDone = true)
        val d = dictation(Mic(2)); d.start()
        eventually(what = "fallback") { d.ui.value.state.fallback }
        assertEquals("buy oat", d.ui.value.state.spoken); assertTrue(d.ui.value.active); assertEquals(DictPhase.AfterStop, d.ui.value.state.phase)
        val end = async(Dispatchers.Default) { d.stop() }
        eventually { "stop" in host.sttFrames }
        host.sttAnswer("""{"type":"final","text":"Buy oat milk."}""", """{"type":"done","text":"Buy oat milk."}""")
        assertEquals("Buy oat milk.", end.await().settled)
    }

    @Test fun `a model that is gone is replaced by the default with every sound so far, and said once`() = runBlocking {
        host.sttFor = { m ->
            if (m != null) FakePiHost.SttScript(script = mapOf(3 to """{"type":"error","code":"unknown_model","message":"No such model.","fallback":false}"""))
            else FakePiHost.SttScript(done = """{"type":"done","text":"All of it."}""")
        }
        val d = dictation(Mic(5), "old"); d.start()
        eventually(what = "the default has all") { host.sttAudio.size == 2 && synchronized(host.sttAudio[1]) { host.sttAudio[1].size() } == 500 }
        assertEquals(listOf<Byte>(1, 2, 3, 4, 5), synchronized(host.sttAudio[1]) { host.sttAudio[1].toByteArray() }.toList().chunked(100).map { it[0] })
        val end = d.stop()
        assertEquals("All of it.", end.settled); assertNull(end.error); assertEquals(listOf("House"), gone.toList())
    }

    @Test fun `stopped before the socket was there - nothing is recorded and nothing hangs`() = runBlocking {
        val gate = CompletableDeferred<Unit>(); var heard = 0
        val link = object : SttLink {
            val ch = kotlinx.coroutines.channels.Channel<SttEvent>(10)
            override val events = kotlinx.coroutines.flow.flow { for (e in ch) emit(e) }
            override fun audio(pcm: ByteArray, len: Int) { heard++ }
            override fun stop() { ch.trySend(SttEvent.Done("")); ch.trySend(SttEvent.Closed) }
            override fun close() {}
        }
        val d = Dictation(scope, Mic(3), object : SttConnector { override suspend fun open(): SttLink { gate.await(); return link } }, doneWaitMs = 30_000)
        d.start()
        val end = async(Dispatchers.Default) { d.stop() }
        kotlinx.coroutines.delay(100); gate.complete(Unit)
        kotlinx.coroutines.withTimeout(5_000) { end.await() }
        assertEquals(0, heard); assertFalse(d.ui.value.active)
    }
}
