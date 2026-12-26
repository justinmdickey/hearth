package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.LastRun
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatControllerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var settings: SettingsStore
    private lateinit var sessions: SessionsRepository
    private lateinit var cache: TranscriptCache

    @Before fun setUp() {
        host.start()
        host.session("s1", "Bins")
        host.entries["s1"] = host.fixture("entries-search.json").toMutableList()
        settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        sessions = SessionsRepository(client, settings, scope)
        cache = TranscriptCache(tmp.newFolder("tc"))
        host.acceptNext(3)
        client.connect(ServerConfig(host.address, host.token))
    }

    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun controller() = ChatController("s1", client, sessions, cache, scope)

    @Test fun `first open attaches without a cursor and shows the whole transcript`() = runBlocking {
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        val attach = host.requestsOfType("sessions.attach").last()
        assertNull(attach.str("since"))
        assertEquals(4, c.state.value.transcript.items.size)
        assertNull(c.state.value.awayKey)
        assertEquals("e4", c.state.value.transcript.lastEntryId)
        c.stop()
    }

    @Test fun `the speed is asked for while the model writes, and the turn's average is there when it ends`() = runBlocking {
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        var now = 0L
        val asked = java.util.concurrent.atomic.AtomicInteger()
        c.clock = { asked.incrementAndGet(); now }
        suspend fun event(at: Long, json: String) { val before = asked.get(); now = at; host.pushEvent("s1", parseObject(json)!!); eventually(what = "the event at $at") { asked.get() > before } }
        val words = "Bins go out on Monday. "
        event(0, """{"type":"agent_start"}""")
        event(500, """{"type":"message_start","message":{"role":"assistant","timestamp":7,"content":[{"type":"text","text":""}]}}""")
        assertNull(c.speed())
        for (i in 1..20) event(500L + i * 100, """{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"$words"}}""")
        eventually(what = "about 58, at four letters a token") { (c.speed() ?: 0) in 45..70 }
        assertNull("not in the state, which draws the whole chat", c.state.value.lastRun)
        event(2500, """{"type":"message_end","message":{"role":"assistant","timestamp":7,"stopReason":"stop","usage":{"output":100},"content":[{"type":"text","text":"${words.repeat(20)}"}]}}""")
        eventually(what = "nothing is written any more") { c.speed() == null }
        event(2600, """{"type":"agent_settled"}""")
        eventually(what = "the average") { c.state.value.lastRun == LastRun(50, 100, 20) }
        event(9000, """{"type":"agent_start"}""")
        eventually(what = "gone") { c.state.value.lastRun == null }
        // Thinking: only the server's count comes, and it draws nothing.
        event(9100, """{"type":"message_start","message":{"role":"assistant","timestamp":8,"content":[{"type":"thinking","thinking":"Bins."}]}}""")
        val before = c.state.value
        for (i in 0..8) event(9100L + i * 300, """{"type":"message_progress","chars":${20 + i * 69},"ms":${i * 300}}""")
        eventually(what = "50, at what the first answer taught") { c.speed() == 50 }
        assertTrue(before === c.state.value)
        c.stop()
    }

    @Test fun `reopening asks since the last entry and marks what arrived while away`() = runBlocking {
        val first = controller(); first.start(); eventually { first.state.value.attached }; first.stop()
        host.entries["s1"]!!.add(parseObject("""{"type":"message","id":"e5","message":{"role":"assistant","timestamp":1764600000000,"content":[{"type":"text","text":"Reminder: it is Thursday"}]}}""")!!)
        val second = controller(); second.start()
        eventually(what = "attach with cursor") { second.state.value.attached && second.state.value.transcript.lastEntryId == "e5" }
        assertEquals("e4", host.requestsOfType("sessions.attach").last().str("since"))
        assertEquals("a:1764600000000:0", second.state.value.awayKey)
        assertEquals(5, second.state.value.transcript.items.size)
        second.stop()
    }

    @Test fun `an unusable cursor replaces the transcript`() = runBlocking {
        val first = controller(); first.start(); eventually { first.state.value.attached }; first.stop()
        host.replaceHistory = true
        val second = controller(); second.start()
        eventually { second.state.value.attached && second.state.value.transcript.items.size == 4 }
        assertNull(second.state.value.awayKey)
        second.stop()
    }

    @Test fun `live events stream into the transcript and advance the cursor`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.pushEvent("s1", parseObject("""{"type":"agent_start"}""")!!)
        host.pushEvent("s1", parseObject("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"Hi"}}""")!!)
        eventually(what = "streamed text") { (c.state.value.transcript.items.lastOrNull() as? AssistantItem)?.text == "Hi" && c.state.value.transcript.running }
        host.pushEvent("s1", parseObject("""{"type":"entry_appended","synthesized":true,"entry":{"type":"message","id":"e9","message":{"role":"assistant","timestamp":77,"content":[{"type":"text","text":"Hi there"}]}}}""")!!)
        host.pushEvent("s1", parseObject("""{"type":"agent_settled"}""")!!)
        eventually { c.state.value.transcript.lastEntryId == "e9" && !c.state.value.transcript.running }
        assertEquals("Hi there", (c.state.value.transcript.items.last() as AssistantItem).text)
        c.stop()
    }

    @Test fun `send puts the prompt and its photo on the wire and echoes it at once`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        assertTrue(c.send("what is this?", listOf(ImageData("QUJD", "image/jpeg"))))
        val cmd = host.requestsOfType("pi.command").last().obj("command")!!
        assertEquals("prompt", cmd.str("type")); assertEquals("what is this?", cmd.str("message"))
        assertEquals("QUJD", cmd.arr("images")!![0].let { (it as kotlinx.serialization.json.JsonObject).str("data") })
        assertNull(cmd.str("streamingBehavior"))
        assertTrue((c.state.value.transcript.items.last() as UserItem).images.isNotEmpty())
        c.stop()
    }

    @Test fun `sending during a run steers it`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.pushEvent("s1", parseObject("""{"type":"agent_start"}""")!!)
        eventually { c.state.value.transcript.running }
        c.send("also this")
        assertEquals("steer", host.requestsOfType("pi.command").last().obj("command")!!.str("streamingBehavior"))
        c.stop()
    }

    @Test fun `a send that cannot reach the server is taken back`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.closeAll(1012); eventually { !client.isConnected }
        assertTrue(!c.send("lost"))
        assertTrue(c.state.value.transcript.items.none { it is UserItem && it.text == "lost" })
        assertEquals("Offline", c.state.value.error)
        c.stop()
    }

    @Test fun `after a reconnect the chat re-attaches from its cursor`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.closeAll(1012)
        host.entries["s1"]!!.add(parseObject("""{"type":"message","id":"e5","message":{"role":"assistant","timestamp":1764600000001,"content":[{"type":"text","text":"while the link was down"}]}}""")!!)
        eventually(what = "catch-up") { c.state.value.transcript.lastEntryId == "e5" }
        assertEquals("e4", host.requestsOfType("sessions.attach").last().str("since"))
        c.stop()
    }

    // 1.13: no session exists until the first message; nothing is created on connect (the old "one conversation, created once" is gone).
    @Test fun `nothing is created on connect and a new conversation is remembered, the old one hidden`() = runBlocking {
        eventually(what = "connected") { client.isConnected }
        assertEquals(null, sessions.ensureCurrent())
        assertEquals(0, host.requestsOfType("sessions.create").size)
        val first = sessions.startNew()
        assertEquals(1, host.requestsOfType("sessions.create").size)
        val req = host.requestsOfType("sessions.create").single()
        assertEquals("/workspace/assistant", req.str("cwd")); assertEquals("durable", req.str("engine"))
        assertEquals(first, sessions.ensureCurrent())                       // remembered, no second create
        assertEquals(1, host.requestsOfType("sessions.create").size)
        val next = sessions.startNew()
        assertTrue(next != first); assertEquals(next, settings.currentSession.first()); assertTrue(first in settings.hidden.first())
    }

    @Test fun `after new the old turns load as history above the new conversation`() = runBlocking {
        eventually(what = "connected") { client.isConnected }
        val old = controller(); old.start(); eventually { old.state.value.transcript.items.isNotEmpty() }
        settings.setCurrentSession("s1"); old.persist(); old.stop()
        settings.archive("s1")
        val fresh = ChatController("s2", client, sessions, cache, scope); fresh.start()
        eventually(what = "history") { fresh.state.value.history.isNotEmpty() }
        assertTrue(fresh.state.value.history.single().items.isNotEmpty()); fresh.stop()
    }

    @Test fun `typing new puts the New line under the old turns, with nothing yet in the new chat`() = runBlocking {
        eventually(what = "connected") { client.isConnected }
        val old = controller(); old.start(); eventually { old.state.value.transcript.items.isNotEmpty() }
        settings.setCurrentSession("s1"); old.persist(); old.stop()
        val id = sessions.startNew()
        val fresh = ChatController(id, client, sessions, cache, scope); fresh.start()
        eventually(what = "history") { fresh.state.value.history.isNotEmpty() }
        val st = fresh.state.value
        assertTrue(st.transcript.items.isEmpty())
        val rows = dev.dickey.hearth.feature.chat.ChatLogic.rows(st.transcript, st.awayKey, emptySet(), st.history, st.approvals, st.freshAt)
        val last = rows.last() as dev.dickey.hearth.feature.chat.Row.Fresh
        assertEquals("fresh", last.key)
        // the old turns come first (they are drawn muted: everything before the last "fresh" row)
        assertTrue(rows.dropLast(1).any { it is dev.dickey.hearth.feature.chat.Row.Message })
        fresh.stop()
    }

    @Test fun `compact sends the compact command`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        c.compact()
        // The attach that just finished also fires a stats request in the background; wait for our own command
        // on the wire instead of racing it for "last".
        eventually(what = "compact command") { host.requestsOfType("pi.command").any { it.obj("command")?.str("type") == "compact" } }
        c.stop()
    }

    // ---- live chat, with a fake mic, fake speech to text and a fake speaker: nothing real is touched ----

    private class FakeMic(val utterances: ArrayDeque<ByteArray?>) : dev.dickey.hearth.voice.MicInput {
        override suspend fun record(onLevel: (Float) -> Unit, stopWhen: (Float, Long, Long) -> Boolean): ByteArray? {
            val next = utterances.removeFirstOrNull()
            if (next == null) { kotlinx.coroutines.awaitCancellation() }
            onLevel(0.3f); stopWhen(0.3f, 0, 0); stopWhen(0f, 1, 0); stopWhen(0f, 5_000, 0)
            return next
        }
    }
    private class FakeStt(val say: String) : dev.dickey.hearth.voice.SpeechToText { override suspend fun transcribe(wav: ByteArray) = say }
    private class FakeSpeaker : dev.dickey.hearth.voice.SpeechOut {
        val spoken = java.util.concurrent.CopyOnWriteArrayList<String>()
        override suspend fun speak(text: String) { spoken += text }
    }

    @Test fun `live chat sends what was heard as a prompt and speaks the reply`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        val speaker = FakeSpeaker()
        val v = dev.dickey.hearth.feature.chat.VoiceModeController(c, scope, FakeMic(ArrayDeque(listOf(byteArrayOf(1)))), FakeStt("is it going to rain"), speaker)
        v.start()
        eventually(what = "prompt sent") { host.requestsOfType("pi.command").any { it.obj("command")?.str("message") == "is it going to rain" } }
        host.pushEvent("s1", parseObject("""{"type":"agent_start"}""")!!)
        host.pushEvent("s1", parseObject("""{"type":"entry_appended","synthesized":true,"entry":{"type":"message","id":"e20","message":{"role":"assistant","timestamp":88,"content":[{"type":"text","text":"Light rain after lunch."}]}}}""")!!)
        host.pushEvent("s1", parseObject("""{"type":"agent_settled"}""")!!)
        eventually(what = "reply spoken") { speaker.spoken.toList() == listOf("Light rain after lunch.") }
        assertEquals("Light rain after lunch.", v.ui.value.reply)
        v.end(); c.stop()
    }

    @Test fun `muting stops listening and a failed transcription does not end the call`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        val failing = object : dev.dickey.hearth.voice.SpeechToText { override suspend fun transcribe(wav: ByteArray): String = throw IllegalStateException("Couldn't transcribe") }
        val v = dev.dickey.hearth.feature.chat.VoiceModeController(c, scope, FakeMic(ArrayDeque(listOf(byteArrayOf(1)))), failing, FakeSpeaker(), errorPauseMs = 2_000) // long enough for the 20 ms poller to always see the error
        v.start()
        eventually(what = "error shown") { v.ui.value.error == "Couldn't transcribe" }
        eventually(what = "back to listening") { v.ui.value.error == null && v.ui.value.phase == dev.dickey.hearth.feature.chat.VoicePhase.Listening }
        v.toggleMute(); assertTrue(v.ui.value.muted)
        assertTrue(host.requestsOfType("pi.command").none { it.obj("command")?.str("type") == "prompt" })
        v.end(); c.stop()
    }

    @Test fun `clearQueue puts clear_queue on the wire for the attached session`() = runBlocking {
        val c = controller(); c.start(); eventually(what = "attached") { c.state.value.attached }
        c.clearQueue()
        eventually(what = "clear_queue") { host.requestsOfType("pi.command").any { it.obj("command")?.str("type") == "clear_queue" } }
        c.stop()
    }
}
