package dev.dickey.hearth.projects

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.ComposerDisk
import dev.dickey.hearth.feature.chat.ComposerKeep
import dev.dickey.hearth.feature.chat.ComposerKept
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.FailedSend
import dev.dickey.hearth.feature.chat.SendIds
import dev.dickey.hearth.feature.projects.DraftStore
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A message keeps one command id for its whole life: the server runs an id once and answers a repeat as done. So a message
 * the server never took goes again under the id it had, and a message that is new never borrows one. Invented data.
 */
class OneIdPerMessageTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun tearDown() { scope.cancel(); runCatching { host.stop() } }

    private fun ids() = host.requestsOfType("pi.command").mapNotNull { it.obj("command") }.filter { it.str("type") == "prompt" }.map { it.str("id") to it.str("message") }

    // ---- the ids themselves ----

    @Test fun `a send that failed and is sent again unchanged keeps its id - changed words are a new message`() {
        val png = ImageData("aGVsbG8=", "image/png")
        val failed = FailedSend("water the plants", emptyList(), "m-1")
        assertEquals("m-1", SendIds.forSend(failed, "water the plants", emptyList()))
        assertNotEquals("m-1", SendIds.forSend(failed, "water the plants today", emptyList()))
        assertNotEquals("the same words with a picture are another message", "m-1", SendIds.forSend(failed, "water the plants", listOf(png)))
        assertNotEquals("nothing failed: a new id every time", SendIds.forSend(null, "a", emptyList()), SendIds.forSend(null, "a", emptyList()))
    }

    @Test fun `each waiting message has its own id, and the same words typed twice are two messages`() {
        var s = SendIds.add(SendIds.add(ComposerState(), "ok"), "ok")
        assertEquals(listOf("ok", "ok"), s.outbox); assertEquals(2, s.outboxIds.toSet().size)
        val (first, second) = s.outboxIds
        // The one that went is taken out by its id, whatever else changed in the list meanwhile.
        s = SendIds.add(s, "third", "m-3")
        s = SendIds.without(s, first)
        assertEquals(listOf("ok", "third"), s.outbox); assertEquals(listOf(second, "m-3"), s.outboxIds)
        assertEquals("an id that is not there changes nothing", s, SendIds.without(s, "m-none"))
        // Back at the front under the same id when it could not go after all.
        assertEquals(listOf(first, second, "m-3"), SendIds.addFirst(s, "ok", first).outboxIds)
    }

    @Test fun `ids are stable once given - a list written before ids were kept gets them once`() {
        val old = ComposerState(outbox = listOf("a", "b"))
        val settled = SendIds.settled(old)
        assertEquals(2, settled.outboxIds.size); assertTrue(settled.outboxIds.none { it.isBlank() })
        assertEquals("settling again changes nothing", settled, SendIds.settled(settled))
    }

    // ---- kept on disk ----

    @Test fun `the waiting messages and their ids, and the id of a failed send, survive the app closing`() {
        val dir = tmp.newFolder("drafts")
        ComposerDisk(DraftStore(dir)).save("c1", "water the plants", listOf("first", "second"), listOf("m-1", "m-2"), failed = "water the plants" to "m-9")
        val kept = ComposerDisk(DraftStore(dir)).load("c1")
        assertEquals(ComposerKept("water the plants", listOf("first", "second"), listOf("m-1", "m-2"), "water the plants" to "m-9"), kept)
        val shown = ComposerKeep.restore(ComposerState(), kept)
        assertEquals(listOf("m-1", "m-2"), shown.outboxIds); assertEquals(listOf("first", "second"), shown.outbox)
        // Opened twice (the screen came back): nothing is doubled, the ids stay.
        assertEquals(shown.outboxIds, ComposerKeep.restore(shown, kept).outboxIds)
        // Only a failed send and no text: still kept; nothing at all: the file goes.
        ComposerDisk(DraftStore(dir)).save("c2", "", emptyList(), failed = "x" to "m-4")
        assertEquals("x" to "m-4", ComposerDisk(DraftStore(dir)).load("c2").failed)
        ComposerDisk(DraftStore(dir)).save("c2", "", emptyList())
        assertEquals(ComposerKept(), ComposerDisk(DraftStore(dir)).load("c2"))
    }

    @Test fun `a list an earlier build wrote is still read, and broken text never throws`() {
        val old = ComposerKeep.unpackAll("""["first","second"]""")
        assertEquals(listOf("first", "second"), old.outbox)
        assertEquals(2, ComposerKeep.restore(ComposerState(), old).outboxIds.filter { it.isNotBlank() }.toSet().size)
        assertEquals(ComposerKept(), ComposerKeep.unpackAll("{not json")); assertEquals(ComposerKept(), ComposerKeep.unpackAll(null)); assertEquals(ComposerKept(), ComposerKeep.unpackAll("7"))
        assertEquals("a row without words is dropped, a failed send without an id is not trusted", ComposerKept(outbox = listOf("a"), ids = listOf("")),
            ComposerKeep.unpackAll("""{"o":[{"t":"a"},{"id":"m-2"},{"t":" "}],"f":{"t":"x"}}"""))
    }

    // ---- on the wire ----

    @Test(timeout = 30000) fun `a message the server never answered goes again under the same id, and the next message under another`() = runBlocking {
        host.start(); host.session("s1", "Plants"); host.acceptNext(3)
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        val client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        client.connect(ServerConfig(host.address, host.token))
        val c = ChatController("s1", client, SessionsRepository(client, settings, scope), TranscriptCache(tmp.newFolder("tc")), scope)
        c.sendTimeoutMs = 300; c.start()
        eventually(what = "attached") { c.state.value.attached }
        // No answer in time: not known whether the server has it.
        host.silentPrompts = true
        assertFalse(c.send("water the plants", id = "m-1"))
        // Refused outright: the server did not take it.
        host.silentPrompts = false; host.refusePrompts.set(1)
        assertFalse(c.send("water the plants", id = "m-1"))
        assertTrue(c.send("water the plants", id = "m-1"))
        assertTrue(c.send("and the herbs"))
        eventually(what = "four prompts") { ids().size == 4 }
        assertEquals(listOf("m-1", "m-1", "m-1"), ids().take(3).map { it.first })
        val last = ids().last()
        assertEquals("and the herbs", last.second); assertTrue(!last.first.isNullOrBlank() && last.first != "m-1")
        client.disconnect()
    }
}
