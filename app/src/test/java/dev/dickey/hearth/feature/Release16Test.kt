package dev.dickey.hearth.feature

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.ChecksStore
import dev.dickey.hearth.eventually
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.FilesApi
import dev.dickey.hearth.voice.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** The 1.6 server contract against the fake host: live speech-to-text, saved checklist ticks, files. */
class Release16Test {
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = OkHttpClient()
    private val cfg get() = ServerConfig(host.address, host.token)

    @Before fun up() { host.start() }
    @After fun down() { scope.cancel(); host.stop() }

    /** Sends [frames] chunks of audio back to back, then waits until cancelled (the person is still talking). No wall-clock pacing: the frames' order, not their timing, is what the tests check. */
    private class FakeMic(val frames: Int) : MicInput {
        override suspend fun record(onLevel: (Float) -> Unit, stopWhen: (Float, Long, Long) -> Boolean): ByteArray? = null
        override suspend fun stream(onPcm: (ByteArray, Int) -> Unit, onLevel: (Float) -> Unit) {
            repeat(frames) { onPcm(ByteArray(3200), 3200); onLevel(0.1f) }
            kotlinx.coroutines.awaitCancellation()
        }
    }

    private fun dictation(frames: Int) = Dictation(scope, FakeMic(frames), WsSttConnector(http) { cfg }, doneWaitMs = 30_000)

    @Test fun `partials replace, finals append, done settles`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(
            script = mapOf(
                1 to """{"type":"partial","text":"okay"}""", 2 to """{"type":"partial","text":"okay switch"}""",
                3 to """{"type":"final","text":"Okay, switch us"}""", 4 to """{"type":"partial","text":"to night"}""",
            ),
            done = """{"type":"done","text":"Okay, switch us to night saver"}""",
        )
        val d = dictation(4)
        val seen = java.util.concurrent.CopyOnWriteArrayList<DictState>()
        // Unconfined so every state is recorded as it is set: a dispatched collector can be starved on a loaded
        // runner and StateFlow conflates, so intermediate states could vanish from [seen] before it ran.
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).also { s -> s.launch(Dispatchers.Unconfined) { d.ui.collect { seen += it.state } } }
        d.start()
        eventually(what = "last partial") { d.ui.value.state.partial == "to night" }
        // the second partial replaced the first; it did not stack on it
        assertTrue(seen.any { it.partial == "okay switch" && it.settled == "" })
        assertTrue(seen.none { it.partial.contains("okay okay") })
        // the final was appended and cleared the partial
        assertTrue(seen.any { it.settled == "Okay, switch us" && it.partial == "" })
        val end = d.stop()
        assertEquals("Okay, switch us to night saver", end.settled); assertEquals("", end.partial)
        assertFalse(d.ui.value.active)
        job.cancel()
        // what went over the wire: start, audio, stop; the bearer token in the header
        assertEquals("Bearer test-token", host.sttAuth)
        assertEquals("start", host.sttFrames.first()); assertTrue(host.sttFrames.any { it == "audio:3200" }); assertEquals("stop", host.sttFrames.last { !it.startsWith("audio") })
    }

    @Test fun `live model down, no partials, the words arrive at stop`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(
            onStart = """{"type":"error","message":"The live model isn't reachable","fallback":true}""",
            script = mapOf(1 to """{"type":"partial","text":"ignored if it ever came"}"""),
            done = """{"type":"done","text":"all at once at the end"}""",
        )
        val d = dictation(3)
        d.start()
        eventually(what = "fallback") { d.ui.value.state.fallback }
        eventually(what = "frames") { host.sttFrames.count { it.startsWith("audio") } >= 2 }           // the client keeps streaming
        assertEquals("", d.ui.value.state.partial); assertEquals("", d.ui.value.state.settled)
        assertTrue(d.ui.value.active)
        val end = d.stop()
        assertEquals("all at once at the end", end.settled); assertTrue(end.fallback)
    }

    @Test fun `a hard error ends dictation with the server's words`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(onStart = """{"type":"error","message":"Speech is switched off","fallback":false}""")
        val d = dictation(2)
        d.start()
        eventually(what = "error") { d.ui.value.state.error != null }
        assertEquals("Speech is switched off", d.ui.value.state.error); assertFalse(d.ui.value.active)
    }

    @Test fun `a refused token or an unreachable server is one plain line`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(failUpgrade = 401)
        val d = dictation(2)
        d.start()
        eventually(what = "error") { d.ui.value.state.error != null }
        assertEquals("The server refused the token", d.ui.value.state.error)
        host.stop()
        val d2 = dictation(2); d2.start()
        eventually(what = "error 2") { d2.ui.value.state.error != null }
        assertEquals("Can't reach the speech service", d2.ui.value.state.error)
    }

    @Test fun `cancel throws the words away and closes`() = runBlocking {
        host.sttScript = FakePiHost.SttScript(script = mapOf(1 to """{"type":"partial","text":"hello"}"""))
        val d = dictation(2); d.start()
        eventually { d.ui.value.state.partial == "hello" }
        d.cancel()
        assertEquals(DictationUi(), d.ui.value)
    }

    @Test fun `reducer rules`() {
        var s = DictState()
        s = DictReducer.apply(s, SttEvent.Partial("a")); s = DictReducer.apply(s, SttEvent.Partial("a b")); assertEquals("a b", s.spoken)
        s = DictReducer.apply(s, SttEvent.Final("A b.")); assertEquals("A b.", s.settled); assertEquals("", s.partial)
        s = DictReducer.apply(s, SttEvent.Partial("c")); assertEquals("A b. c", s.spoken)
        s = DictReducer.apply(s, SttEvent.Closed); assertEquals("A b. c", s.settled); assertTrue(s.done)       // a closed socket keeps what was heard
        assertEquals("x y", joinWords(" x ", "y ")); assertEquals("y", joinWords("", "y"))
    }

    // ---- checklist ticks ----

    @Test fun `ticks are saved, listed, and a queued tick is sent when the server is back`() = runBlocking {
        val store = ChecksStore(BrainApi(http) { cfg }, "s1", scope)
        store.set("e1", 0, 1, true, 3, listOf(false, false, true))
        eventually(what = "saved") { host.brain.checks["s1|e1:0"]?.getOrNull(1) == true }
        assertTrue(store.isChecked("e1", 0, 1, false)); assertTrue(store.isChecked("e1", 0, 2, true)); assertFalse(store.isChecked("e1", 0, 0, false))
        // a second phone sees it
        val other = ChecksStore(BrainApi(http) { cfg }, "s1", scope); other.load()
        assertTrue(other.isChecked("e1", 0, 1, false))
        // offline: shows at once, waits, goes on the next load
        host.brain.failChecks = true
        store.set("e1", 0, 0, true, 3, listOf(false, false, true))
        assertTrue(store.isChecked("e1", 0, 0, false))
        eventually { store.pending == 1 }
        host.brain.failChecks = false
        store.load()
        assertEquals(0, store.pending)
        assertEquals(true, host.brain.checks["s1|e1:0"]?.getOrNull(0))
        assertTrue(store.isChecked("e1", 0, 0, false))
    }

    @Test fun `ticks of another conversation are not mixed in`() = runBlocking {
        host.brain.checks["s2|e9:0"] = mutableListOf(true)
        val api = BrainApi(http) { cfg }
        assertTrue(api.checks("s1").isEmpty()); assertEquals(mapOf("e9:0" to listOf(true)), api.checks("s2"))
    }

    // ---- files ----

    @Test fun `files come with the bearer token, a missing one is null`() = runBlocking {
        host.files["invite.png"] = byteArrayOf(1, 2, 3)
        val api = FilesApi(http) { cfg }
        assertArrayEquals(byteArrayOf(1, 2, 3), api.bytes("invite.png"))
        assertNull(api.bytes("nope.png"))
        assertNull(FilesApi(http) { ServerConfig(host.address, "wrong") }.bytes("invite.png"))
        assertNull(api.bytes("invite.png", maxBytes = 2))
        assertEquals("/api/files/invite.png", host.fileRequests.first())
    }
}
