package dev.dickey.hearth.projects

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.ChatOrder
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.ChatMeta
import dev.dickey.hearth.feature.chat.ChatSeat
import dev.dickey.hearth.feature.chat.ChatSeats
import dev.dickey.hearth.feature.chat.ComposerDisk
import dev.dickey.hearth.feature.chat.ComposerKeep
import dev.dickey.hearth.feature.chat.ComposerKept
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.profiles.ModelFormat
import dev.dickey.hearth.feature.projects.DraftStore
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Projects, finishing: which session a chat's screen listens to, what its message box keeps, and news that arrives out of order. Invented data. */
class ChatSeatTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun chat(session: String = "c1", switches: Int = 0, title: String = "Trip notes", engine: String = "claude-code") =
        ChatSummary("c1", title, sessionId = session, engineSwitches = switches, engine = engine, model = ModelRef(if (engine == "durable") "llm-collective" else "claude-code", "m-$switches"))

    // ---- news out of order

    @Test fun `an older answer never moves a chat back to the session it left`() {
        val now = chat("c1-s1", 1, engine = "durable")
        val late = chat("c1", 0, title = "Trip notes, renamed")
        val kept = ChatOrder.settle(now, late)
        assertEquals("c1-s1", kept.sessionId); assertEquals(1, kept.engineSwitches); assertEquals("durable", kept.engine); assertEquals(now.model, kept.model)
        assertEquals("the rest of the news is still taken", "Trip notes, renamed", kept.title)
    }

    @Test fun `newer and equal answers are taken as they are`() {
        val back = chat("c1", 2)
        assertEquals(back, ChatOrder.settle(chat("c1-s1", 1, engine = "durable"), back))
        val same = chat("c1-s1", 1, title = "Renamed", engine = "durable")
        assertEquals(same, ChatOrder.settle(chat("c1-s1", 1, engine = "durable"), same))
        assertEquals(same, ChatOrder.settle(null, same))
    }

    @Test fun `a list read before the switch does not undo it, and other chats are untouched`() {
        val other = ChatSummary("c2", "Other")
        val out = ChatOrder.settle(listOf(chat("c1-s1", 1, engine = "durable"), other), listOf(other.copy(title = "Other, renamed"), chat("c1", 0)))
        assertEquals("Other, renamed", out[0].title); assertEquals("c1-s1", out[1].sessionId)
        val plain = listOf(ChatSummary("a", "A"))
        assertTrue("nothing switched: the list is used as read", ChatOrder.settle(listOf(ChatSummary("a", "Old")), plain) === plain)
    }

    // ---- the seat

    @Test fun `the chat list says where a chat runs`() {
        assertEquals(ChatSeat("c1", 0), ChatSeats.seat("c1", chat(), null, emptyMap()))
        assertEquals(ChatSeat("c1-s1", 1), ChatSeats.seat("c1", chat("c1-s1", 1), ChatSeat("c1", 0), emptyMap()))
    }

    @Test fun `a list that forgets the chat for a moment does not move its screen`() {
        assertEquals(ChatSeat("c1-s1", 1), ChatSeats.seat("c1", null, ChatSeat("c1-s1", 1), emptyMap()))
    }

    @Test fun `a cold start without the list opens the session saved beside the chat`() {
        val saved = ChatMeta.of("Trip notes", "Opus", null, null, null, "c1-s1", 1)
        assertEquals(ChatSeat("c1-s1", 1), ChatSeats.seat("c1", null, null, saved))
        assertEquals(ChatSeat("c1", 0), ChatSeats.seat("c1", null, null, ChatMeta.of("Trip notes", "Opus", null, null, null)))
        assertFalse("a chat that never switched saves no session", ChatMeta.of("T", null, null, null, null, null, 0).containsKey("session"))
    }

    @Test fun `each session of a chat has its own view model, and one that was let go is never handed back`() {
        assertEquals("draft", ChatSeats.key("", ChatSeat(""), 0))
        assertEquals("an unswitched chat keeps its old key", "c1", ChatSeats.key("c1", ChatSeat("c1"), 0))
        val first = ChatSeats.key("c1", ChatSeat("c1-s1", 1), 1)
        val backToStart = ChatSeats.key("c1", ChatSeat("c1", 0), 1)
        assertEquals(3, setOf("c1", first, backToStart).size)
        assertTrue(ChatSeats.key("c1", ChatSeat("c1", 2), 2) != ChatSeats.key("c1", ChatSeat("c1", 2), 3))
    }

    // ---- the message box on disk

    @Test fun `typed text and waiting messages come back after the app was closed`() {
        val dir = tmp.newFolder("drafts")
        ComposerDisk(DraftStore(dir)).save("c1", "half a thought", listOf("first, typed offline", "second \"quoted\"\nline"))
        val again = ComposerDisk(DraftStore(dir))
        assertEquals("half a thought", again.load("c1").text); assertEquals(listOf("first, typed offline", "second \"quoted\"\nline"), again.load("c1").outbox)
        assertEquals("another chat has its own box", ComposerKept(), again.load("c2"))
        again.save("", "for the new chat", emptyList())
        assertEquals("for the new chat", again.load("").text)
    }

    @Test fun `an empty box leaves nothing on disk`() {
        val dir = tmp.newFolder("drafts"); val disk = ComposerDisk(DraftStore(dir))
        disk.save("c1", "x", listOf("y")); disk.save("c1", "", emptyList())
        assertEquals(ComposerKept(), disk.load("c1"))
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test fun `restoring never overwrites text already in the box and never doubles a waiting message`() {
        val kept = ComposerKept("old words", listOf("a", "b"))
        assertEquals("old words", ComposerKeep.restore(ComposerState(), kept).text)
        val carried = ComposerKeep.restore(ComposerState(text = "carried over the switch", outbox = listOf("a")), kept)
        assertEquals("carried over the switch", carried.text); assertEquals(listOf("a", "b"), carried.outbox)
        assertEquals(emptyList<String>(), ComposerKeep.unpack("not json")); assertEquals(emptyList<String>(), ComposerKeep.unpack(null))
        assertNull(ComposerKeep.pack(emptyList()))
    }

    // ---- Opus Plan

    @Test fun `Opus Plan is two models, so its row never names one id underneath`() {
        val plan = ModelInfo("opusplan", "Claude Opus Plan", "claude-code", 1_000_000, resolvedModel = "claude-sonnet-5-6", description = "Opus 5.6 plans, Sonnet 5.6 does the work")
        assertEquals("Opus Plan", ModelFormat.title(plan)); assertNull(ModelFormat.caption(plan))
        assertNull(ModelFormat.caption(ModelInfo("best", "Claude (best available)", "claude-code", null, resolvedModel = "claude-fable-5-2")))
        assertEquals("an id of an unknown shape is still shown", "claude-sonnet-next", ModelFormat.caption(ModelInfo("sonnet", "Sonnet", "claude-code", null, resolvedModel = "claude-sonnet-next")))
    }

    // ---- letting go of a session

    @Test fun `a chat opened a moment ago is not detached underneath itself`() = runBlocking {
        val host = FakePiHost(); host.start(); host.acceptNext(2); host.attachDelayMs = 300
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        try {
            client.connect(ServerConfig(host.address, host.token))
            eventually(what = "connected") { client.isConnected }
            // Something in the background read the chat and is about to let go of it...
            client.request("sessions.attach", "s1")
            var open: String? = null
            // ...when the person opens it: the screen marks it open, then attaches (the server takes a moment).
            open = "s1"
            val attach = async { client.request("sessions.attach", "s1") }
            delay(50)
            assertFalse("the background reader asks under the same lock and keeps its hands off", client.detachUnless("s1") { open == "s1" })
            attach.await()
            assertTrue(host.requestsOfType("sessions.detach").isEmpty())
            // Nobody holds it: it is let go.
            open = null
            assertTrue(client.detachUnless("s1") { open == "s1" })
            assertEquals(listOf("s1"), host.requestsOfType("sessions.detach").map { it.str("sessionId") })
        } finally { client.disconnect(); scope.cancel(); host.stop() }
    }
}
