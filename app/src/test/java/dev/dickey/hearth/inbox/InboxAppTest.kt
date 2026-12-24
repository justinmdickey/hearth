package dev.dickey.hearth.inbox

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.InboxCache
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.chat.ChatLink
import dev.dickey.hearth.feature.chat.ChatLinks
import dev.dickey.hearth.feature.inbox.InboxLogic
import dev.dickey.hearth.feature.inbox.drawerInbox
import dev.dickey.hearth.inbox.FakeInbox.Companion.approvalRow
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Inbox with the app's own wiring (the real container and REST clients) against the in-memory server: a notification of
 * another profile's chat, and a server from before the Inbox. Invented data.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application: the real one would build its own container beside the one under test, on the same files.
@Config(sdk = [34], application = Application::class)
class InboxAppTest {
    private val fake = FakeInbox()
    private val server = MockWebServer()
    private lateinit var container: AppContainer

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse = if (fake.owns(request)) fake.handle(request) else MockResponse.Builder().code(404).build() }
        server.start()
        fake.items["personal"] = listOf(
            approvalRow(chat("c1", "Shed plans", "personal", "needs_you", "approval"), "a1", "rm notes/old.txt"),
            row(chat("c2", "Seed order", "personal", "unseen")),
        )
        fake.items["work"] = listOf(row(chat("w1", "Quarter numbers", "work", "needs_you", "failed")), row(chat("w2", "Hiring notes", "work", "unseen")))
        val app: Application = ApplicationProvider.getApplicationContext()
        container = AppContainer(app, PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(server.url("/").toString().trimEnd('/'), "test-token")) }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); runCatching { server.close() } }

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what"); Thread.sleep(20) }
    }
    private fun open() = runBlocking { assertTrue(container.profiles.refresh()); container.reloadProfileScope() }

    @Test fun `the Inbox of the active profile is read with the rest of the profile`() {
        open()
        val st = container.inbox.state.value
        assertTrue(st.available)
        assertEquals("personal", st.profile)
        assertEquals(listOf("a1", "c2"), st.items.map { it.id })
        assertEquals(1, drawerInbox(st, false) {}!!.needsYou)
        until("the chat list") { container.chatIndex.chats.value.any { it.id == "c1" } }
        assertEquals("the chat list carries the same marks", "needs_you", container.chatIndex.chats.value.first { it.id == "c1" }.inbox?.state)
    }

    @Test fun `a notification for a Work chat opens Work, then the chat, and Back shows Work's Inbox`() {
        open()
        // What a tap on the notification does (MainActivity): remember where Back leads, then open across profiles.
        container.inboxReturn.value = "w1"
        runBlocking { container.openAcrossProfiles("w1") }
        assertEquals("work", container.profiles.state.value.active)
        assertEquals("work", fake.active)
        until("the chat to be open") { container.sessions.current.value == "w1" }
        val st = container.inbox.state.value
        assertEquals("work", st.profile)
        assertEquals(listOf("w1", "w2"), st.items.map { it.id })
        assertTrue("nothing of Personal in Work's Inbox", st.items.all { it.chat.profileId == "work" })
        assertEquals(1, st.needsYou)
        assertTrue("Back from this chat leads to the Inbox", InboxLogic.backToInbox(container.inboxReturn.value == container.sessions.current.value, st.available))
        assertEquals("Personal still needs you: a dot on its chip, no more", setOf("personal"), st.otherNeeds)
        assertTrue(container.chatIndex.chats.value.none { it.profileId == "personal" })
    }

    @Test fun `a link to an older chat opens it at its message, in the profile on the screen only, or says why not`() {
        open(); until("the chat list") { container.chatIndex.chats.value.any { it.id == "c1" } }
        fun open(chat: String, message: String? = null) = runBlocking { ChatLinks.open(container, ChatLink(chat, message)) }
        container.inboxReturn.value = "c1"
        assertNull(open("c2", "m7")); until("the chat") { container.sessions.current.value == "c2" }
        assertEquals(ChatLink("c2", "m7"), container.chatFocus.value); assertNull("Back leads home, not to the Inbox", container.inboxReturn.value)
        assertEquals("another profile's chat stays closed", ChatLinks.ELSEWHERE, open("w1", "m1"))
        assertEquals(ChatLinks.GONE, open("never", "m1"))
        assertEquals("personal", container.profiles.state.value.active); assertEquals("c2", container.sessions.current.value); assertEquals(ChatLink("c2", "m7"), container.chatFocus.value)
        assertNull(open("c1")); assertNull("no message to land on", container.chatFocus.value)
        server.close(); assertNotNull("without the server a chat not known here stays closed", open("w2")); assertEquals("personal", container.profiles.state.value.active)
    }

    @Test fun `on a server from before the Inbox nothing of it shows and nothing is asked`() {
        fake.enabled = false
        open()
        val st = container.inbox.state.value
        assertFalse(st.available)
        assertNull("no Inbox row in the drawer", drawerInbox(st, false) {})
        assertFalse(fake.calls.any { it.contains("/api/inbox") || it.contains("/settle") || it.contains("/snooze") })
        // A notification tap works as before, and Back does what it always did.
        container.inboxReturn.value = "w1"
        runBlocking { container.openAcrossProfiles("w1") }
        until("the chat to be open") { container.sessions.current.value == "w1" }
        assertEquals("work", container.profiles.state.value.active)
        assertFalse(InboxLogic.backToInbox(true, container.inbox.state.value.available))
        assertNotNull(container.chatIndex.chats.value.firstOrNull { it.id == "w1" })
        assertFalse(fake.calls.any { it.contains("/api/inbox") })
    }

    @Test fun `after a switch nothing of Work is left while Personal is still being asked`() {
        fake.active = "work"
        open()
        until("Work's Inbox") { container.inbox.state.value.items.map { it.id } == listOf("w1", "w2") }
        // A slow server: the chat list of the new profile does not come.
        val gate = java.util.concurrent.CountDownLatch(1)
        fake.slow["/api/chats"] = gate; fake.slow["/api/inbox"] = gate
        val switch = container.scope.launch { container.switchProfile("personal") }
        try {
            until("the switch") { container.profiles.state.value.active == "personal" }
            val end = System.currentTimeMillis() + 3_000
            while (container.inbox.state.value.items.isNotEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
            assertEquals("no row of Work under Personal", emptyList<String>(), container.inbox.state.value.items.map { it.id })
            assertEquals("personal", container.inbox.state.value.profile)
        } finally { gate.countDown() }
        runBlocking { switch.join() }
        assertEquals(listOf("a1", "c2"), container.inbox.state.value.items.map { it.id })
    }

    @Test fun `a server that answers with an error has not lost its Inbox`() {
        // This phone kept a copy the last time.
        val cache = InboxCache(java.io.File(container.app.filesDir, "inbox"))
        val here = server.url("/").toString().trimEnd('/')
        for (code in listOf(401, 503)) {
            cache.save(here, "personal", fake.list("personal"))
            fake.refuse["/api/server-info"] = code
            open()
            val st = container.inbox.state.value
            assertTrue("$code: the Inbox is still there", st.available); assertTrue(st.offline)
            assertEquals(listOf("a1", "c2"), st.items.map { it.id })
            assertNotNull("$code: and so is the copy", cache.load(here, "personal"))
        }
        fake.refuse.clear()
        assertTrue(runBlocking { container.inbox.refresh() })
        assertFalse(container.inbox.state.value.offline)
    }

    @Test fun `a notification names the profile only where there is an Inbox`() {
        open()
        until("the chat list") { container.chatIndex.chats.value.any { it.id == "c1" } }
        assertEquals("Personal", container.notifier.profileOf("c1"))
        assertNull("a chat nobody has heard of", container.notifier.profileOf("w9"))
    }

    @Test fun `on a server from before the Inbox a notification names no profile`() {
        fake.enabled = false
        open()
        until("the chat list") { container.chatIndex.chats.value.any { it.id == "c1" } }
        assertNull(container.notifier.profileOf("c1"))
    }

    @Test fun `the chat of a notification is taken from it once`() {
        val i = android.content.Intent().putExtra(dev.dickey.hearth.notify.Notifier.EXTRA_SESSION, "w1")
        assertEquals("w1", dev.dickey.hearth.notify.Notifier.takeSession(i))
        assertNull("a rotation finds nothing to open", dev.dickey.hearth.notify.Notifier.takeSession(i))
        assertNull(dev.dickey.hearth.notify.Notifier.takeSession(null))
    }
}
