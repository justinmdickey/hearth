package dev.dickey.hearth.inbox

import dev.dickey.hearth.data.InboxCache
import dev.dickey.hearth.data.InboxMark
import dev.dickey.hearth.data.InboxRepository
import dev.dickey.hearth.inbox.FakeInbox.Companion.T0
import dev.dickey.hearth.inbox.FakeInbox.Companion.approvalRow
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.BrainException
import dev.dickey.hearth.net.ChatParse
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.ProfilesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Inbox between the screen and the server, with the real REST clients against an in-memory fake: what is read, what is
 * sent and how often, what is kept on the phone, and that nothing of one profile reaches another. Invented data.
 */
class InboxDataTest {
    private val fake = FakeInbox()
    private val server = MockWebServer().also { s ->
        s.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse = if (fake.owns(request)) fake.handle(request) else MockResponse.Builder().code(404).build() }
        s.start()
    }
    private val up = ServerConfig(server.url("/").toString().trimEnd('/'), "test-token")
    /** An address nothing listens on: every call fails as it does without a connection. */
    private val dead = MockWebServer().let { d -> d.start(); val a = d.url("/").toString().trimEnd('/'); d.close(); ServerConfig(a, "test-token") }
    @Volatile private var cfg = up
    @Volatile private var profile: String? = "personal"
    private val http = OkHttpClient()
    private val api = ChatsApi(http, { profile }) { cfg }
    private val brain = BrainApi(http, { profile }) { cfg }
    private val info = ProfilesApi(http) { cfg }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 64)
    private val connected = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    private val dir = File(System.getProperty("java.io.tmpdir"), "hearth-inbox-test-${System.nanoTime()}")

    private fun repo(holdMs: Long = 150, cache: InboxCache? = InboxCache(dir)) = InboxRepository(
        api, hasInbox = { info.serverInfo().features.inbox }, profile = { profile }, others = { fake.profiles.map { it.first } },
        answerApproval = { id, allow -> brain.answerApproval(id, allow) }, isGone = { (it as? BrainException)?.status == 404 },
        server = { up.address }, cache = cache, frames = frames, connected = connected, scope = scope, holdMs = holdMs,
    ).also { val end = System.currentTimeMillis() + 5_000; while ((frames.subscriptionCount.value == 0 || connected.subscriptionCount.value == 0) && System.currentTimeMillis() < end) Thread.sleep(5) }

    @After fun tearDown() { scope.cancel(); runCatching { server.close() }; dir.deleteRecursively() }

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what"); Thread.sleep(10) }
    }
    private fun answers() = fake.calls.filter { it.startsWith("POST /api/brain/approvals/") }
    private fun push(profile: String, needs: Int) = frames.tryEmit(Frame("inbox.changed", null, null, buildJsonObject {
        put("v", 1); put("type", "inbox.changed"); put("profile", profile); put("counts", buildJsonObject { put("needs_you", needs); put("working", 0); put("unseen", 0); put("snoozed", 0) })
    }))

    private fun seed() {
        fake.items["personal"] = listOf(
            approvalRow(chat("c1", "Shed plans", "personal", "needs_you", "approval"), "a1", "rm notes/old.txt", index = 1, count = 2),
            approvalRow(chat("c1", "Shed plans", "personal", "needs_you", "approval"), "a2", "ls notes", index = 2, count = 2),
            row(chat("c2", "Seed order", "personal", "unseen", preview = "Ordered the beans")),
            row(chat("c3", "Tax folder", "personal", "snoozed", snoozedUntil = T0 + 3_600_000)),
        )
        fake.items["work"] = listOf(row(chat("w1", "Quarter numbers", "work", "needs_you", "failed")), row(chat("w2", "Hiring notes", "work", "unseen")))
    }

    @Test fun `the chat object carries what the server says of it, and an older one carries nothing`() {
        val c = ChatParse.chat(chat("c3", "Tax folder", "personal", "snoozed", snoozedUntil = T0 + 5))!!
        assertEquals(InboxMark("snoozed", null, T0, T0 + 5), c.inbox)
        assertTrue(c.inbox!!.snoozed)
        assertNull(ChatParse.chat(buildJsonObject { put("id", "c9"); put("title", "Old") })!!.inbox)
    }

    @Test fun `the list is read for the profile on screen only`() = runBlocking {
        seed()
        val r = repo()
        assertTrue(r.refresh())
        val st = r.state.value
        assertTrue(st.available)
        assertEquals(listOf("a1", "a2", "c2", "c3"), st.items.map { it.id })
        assertEquals("two approvals are two things that need you, as the server counts them", 2, st.needsYou)
        assertEquals(2, st.list!!.counts.needsYou)
        assertTrue(fake.calls.contains("GET /api/inbox?profile=personal"))
        assertEquals("rm notes/old.txt", st.items[0].approval!!.detail)
        assertEquals(1 to 2, st.items[0].index to st.items[0].count)
    }

    @Test fun `a row of another profile in the answer is dropped`() = runBlocking {
        fake.items["personal"] = listOf(row(chat("c2", "Seed order", "personal", "unseen")), row(chat("w1", "Quarter numbers", "work", "needs_you", "failed")))
        val r = repo()
        r.refresh()
        assertEquals(listOf("c2"), r.state.value.items.map { it.id })
        assertEquals(0, r.state.value.needsYou)
    }

    @Test fun `Allow sends one answer for that approval and the other stays`() = runBlocking {
        seed()
        val r = repo()
        r.refresh()
        val first = r.state.value.items.first { it.id == "a1" }
        r.answer(first, true)!!.join()
        // A second tap on the same row while or after: nothing more for it.
        until("the list after the answer") { r.state.value.items.none { it.id == "a1" } }
        assertNull("the row is gone: nothing to answer twice", r.state.value.items.firstOrNull { it.id == "a1" })
        assertNull("a tap that was already on its way does nothing", r.answer(first, true))
        Thread.sleep(200)
        assertEquals(listOf("POST /api/brain/approvals/a1?profile=personal {\"decision\":\"allow\"}"), answers())
        assertEquals(listOf("a2", "c2", "c3"), r.state.value.items.map { it.id })
    }

    @Test fun `Deny sends deny, once`() = runBlocking {
        seed()
        val r = repo()
        r.refresh()
        r.answer(r.state.value.items.first { it.id == "a2" }, false)!!.join()
        assertEquals(1, answers().size)
        assertTrue(answers().single().contains("/api/brain/approvals/a2")); assertTrue(answers().single().contains("\"decision\":\"deny\""))
    }

    @Test fun `not found means expired, and it is not tried again`() = runBlocking {
        seed(); fake.gone += "a1"
        val r = repo()
        r.refresh()
        val item = r.state.value.items.first { it.id == "a1" }
        r.answer(item, true)!!.join()
        assertEquals(setOf("a1"), r.state.value.expired)
        assertNotNull("the row stays where it is", r.state.value.items.firstOrNull { it.id == "a1" })
        assertNull("an expired row cannot be answered", r.answer(item, true))
        assertNull(r.answer(item, false))
        Thread.sleep(300)
        assertEquals("one call, no retry", 1, answers().size)
        // The next list says what is true now.
        fake.items["personal"] = fake.items["personal"]!!.filter { it["id"].toString() != "\"a1\"" }
        r.refresh()
        assertTrue(r.state.value.expired.isEmpty()); assertTrue(r.state.value.items.none { it.id == "a1" })
    }

    @Test fun `settle then Undo sends nothing`() = runBlocking {
        seed()
        val r = repo(holdMs = 400)
        r.refresh()
        val done = r.state.value.items.first { it.id == "c2" }
        r.put(done, null, "Settled")
        assertEquals("Settled", r.state.value.held?.label)
        assertTrue("the row leaves at once", r.state.value.items.none { it.id == "c2" })
        r.undo()
        assertNull(r.state.value.held)
        assertEquals("the row is back in its place", listOf("a1", "a2", "c2", "c3"), r.state.value.items.map { it.id })
        Thread.sleep(900)
        assertEquals(emptyList<String>(), fake.changing())
    }

    @Test fun `settle without Undo sends one call when the bar goes`() = runBlocking {
        seed()
        val r = repo(holdMs = 300)
        r.refresh()
        r.put(r.state.value.items.first { it.id == "c2" }, null, "Settled")
        assertEquals("nothing while the bar is up", emptyList<String>(), fake.changing())
        until("the settle") { fake.changing().isNotEmpty() }
        until("the bar to go") { r.state.value.held == null && r.state.value.hidden.isEmpty() }
        Thread.sleep(400)
        assertEquals(listOf("POST /api/chats/c2/settle?profile=personal"), fake.changing())
        assertTrue(r.state.value.items.none { it.id == "c2" })
    }

    @Test fun `snooze sends the chosen time, and leaving the screen sends it at once`() = runBlocking {
        seed()
        val r = repo(holdMs = 60_000)
        r.refresh()
        r.put(r.state.value.items.first { it.id == "c2" }, T0 + 7_200_000, "Snoozed until 6 PM")
        assertEquals(emptyList<String>(), fake.changing())
        r.flush()
        assertEquals(listOf("POST /api/chats/c2/snooze?profile=personal {\"until\":${T0 + 7_200_000}}"), fake.changing())
        assertNull(r.state.value.held)
    }

    @Test fun `a second action makes the first one final`() = runBlocking {
        seed()
        fake.items["personal"] = fake.items["personal"]!! + row(chat("c5", "Fence quote", "personal", "unseen"))
        val r = repo(holdMs = 60_000)
        r.refresh()
        r.put(r.state.value.items.first { it.id == "c2" }, null, "Settled")
        r.put(r.state.value.items.first { it.id == "c5" }, null, "Settled")
        until("the first settle") { fake.changing().isNotEmpty() }
        assertEquals(listOf("POST /api/chats/c2/settle?profile=personal"), fake.changing())
        r.undo()
        Thread.sleep(200)
        assertEquals("the undone one was never sent", listOf("POST /api/chats/c2/settle?profile=personal"), fake.changing())
    }

    @Test fun `waking a snoozed chat sends until null`() = runBlocking {
        seed()
        val r = repo()
        r.refresh()
        r.wake(r.state.value.items.first { it.id == "c3" })!!.join()
        assertEquals(listOf("POST /api/chats/c3/snooze?profile=personal {\"until\":null}"), fake.changing())
    }

    @Test fun `an approval is never settled or snoozed`() = runBlocking {
        seed()
        val r = repo(holdMs = 50)
        r.refresh()
        r.put(r.state.value.items.first { it.id == "a1" }, null, "Settled")
        assertNull(r.state.value.held)
        Thread.sleep(300)
        assertEquals(emptyList<String>(), fake.changing())
    }

    @Test fun `in Personal, a Work event changes only the dot`() = runBlocking {
        seed()
        fake.items["work"] = emptyList()
        val r = repo()
        r.refresh()
        val before = r.state.value
        assertTrue(before.otherNeeds.isEmpty())
        val reads = fake.calls.size
        push("work", 3)
        until("the dot") { r.state.value.otherNeeds == setOf("work") }
        Thread.sleep(400)
        val after = r.state.value
        assertEquals("the list, the counts and the number are Personal's, untouched", before.copy(otherNeeds = setOf("work")), after)
        assertEquals(2, after.needsYou)
        assertEquals("nothing of Work was fetched", reads, fake.calls.size)
        push("work", 0)
        until("the dot to go") { r.state.value.otherNeeds.isEmpty() }
        // A chat of Work that changed is none of this list's business either.
        frames.tryEmit(Frame("chats.changed", null, null, buildJsonObject { put("type", "chats.changed"); put("chat", chat("w1", "Quarter numbers", "work", "needs_you", "failed")) }))
        Thread.sleep(400)
        assertEquals(reads, fake.calls.size)
        assertEquals(before, r.state.value)
    }

    @Test fun `an event for this profile reads its list again`() = runBlocking {
        seed()
        val r = repo()
        r.refresh()
        fake.items["personal"] = fake.items["personal"]!! + row(chat("c8", "Gutter repair", "personal", "needs_you", "failed"))
        push("personal", 2)
        until("the new row") { r.state.value.items.any { it.id == "c8" } }
        assertEquals(3, r.state.value.needsYou)
    }

    @Test fun `at connect the other profile gets a dot and nothing else is kept of it`() = runBlocking {
        seed()
        val r = repo()
        connected.tryEmit(1)
        until("the dot") { r.state.value.otherNeeds == setOf("work") }
        assertTrue(r.state.value.items.all { it.chat.profileId == "personal" })
        assertFalse("no copy of Work on the phone", dir.listFiles().orEmpty().any { it.readText().contains("Quarter numbers") })
    }

    @Test fun `switching profile shows only the other profile's rows`() = runBlocking {
        seed()
        val r = repo()
        r.refresh()
        profile = "work"
        r.reload()
        val st = r.state.value
        assertEquals("work", st.profile)
        assertEquals(listOf("w1", "w2"), st.items.map { it.id })
        assertEquals(1, st.needsYou)
        assertFalse("Work never carries a dot for itself", "work" in st.otherNeeds)
        assertEquals(setOf("personal"), st.otherNeeds)
    }

    @Test fun `a held settle goes out under its own profile when the profile is switched`() = runBlocking {
        seed()
        val r = repo(holdMs = 60_000)
        r.refresh()
        r.put(r.state.value.items.first { it.id == "c2" }, null, "Settled")
        profile = "work"
        r.reload()
        until("the held settle") { fake.changing().isNotEmpty() }
        assertEquals(listOf("POST /api/chats/c2/settle?profile=personal"), fake.changing())
        assertNull(r.state.value.held); assertTrue(r.state.value.hidden.isEmpty())
    }

    @Test fun `offline with a kept list, nothing is sent and nothing is kept for later`() = runBlocking {
        seed()
        repo().refresh()
        // The app starts again without a connection.
        cfg = dead
        val r = repo(holdMs = 50)
        r.restore()
        assertEquals("the kept list shows at once", listOf("a1", "a2", "c2", "c3"), r.state.value.items.map { it.id })
        assertFalse(r.refresh())
        val st = r.state.value
        assertTrue(st.offline); assertEquals(4, st.items.size)
        val sent = fake.calls.size
        assertNull(r.answer(st.items.first { it.id == "a1" }, true))
        assertNull(r.answer(st.items.first { it.id == "a1" }, false))
        r.put(st.items.first { it.id == "c2" }, null, "Settled")
        assertNull(r.wake(st.items.first { it.id == "c3" }))
        assertNull(r.state.value.held); assertTrue(r.state.value.hidden.isEmpty())
        // The connection is back: nothing was waiting to go.
        cfg = up
        assertTrue(r.refresh())
        Thread.sleep(300)
        assertFalse(r.state.value.offline)
        assertEquals(emptyList<String>(), fake.changing())
        assertTrue(fake.calls.size > sent)
    }

    @Test fun `offline with nothing kept says so`() = runBlocking {
        cfg = dead
        val r = repo()
        r.restore()
        assertFalse(r.refresh())
        val st = r.state.value
        assertTrue(st.offline); assertTrue(st.asked); assertNull(st.list)
    }

    @Test fun `the kept list of one profile is never shown for another`() = runBlocking {
        seed()
        repo().refresh()
        cfg = dead
        profile = "work"
        val r = repo()
        r.restore()
        assertNull("Work has no copy: Personal's is not shown in its place", r.state.value.list)
        r.refresh()
        assertNull(r.state.value.list)
    }

    @Test fun `an older server has no Inbox at all`() = runBlocking {
        seed(); fake.enabled = false
        val r = repo()
        assertTrue(r.refresh())
        assertFalse(r.state.value.available)
        assertNull(r.state.value.list); assertEquals(0, r.state.value.needsYou)
        assertFalse("its routes are not even asked", fake.calls.any { it.contains("/api/inbox") })
        // Events it would never send change nothing.
        push("personal", 2); push("work", 2)
        Thread.sleep(400)
        assertFalse(r.state.value.available); assertTrue(r.state.value.otherNeeds.isEmpty())
        assertFalse(fake.calls.any { it.contains("/api/inbox") })
    }

    @Test fun `a server that drops the Inbox drops the kept copy too`() = runBlocking {
        seed()
        repo().refresh()
        fake.enabled = false
        val r = repo()
        r.restore()
        r.refresh()
        assertFalse(r.state.value.available)
        assertNull(InboxCache(dir).load(up.address, "personal"))
    }

    // ---- found by the review of the Inbox

    @Test fun `a second settle never cancels the first one's call on its way`() = runBlocking {
        seed()
        fake.items["personal"] = fake.items["personal"]!! + row(chat("c5", "Fence quote", "personal", "unseen"))
        val gate = java.util.concurrent.CountDownLatch(1)
        fake.slow["/api/chats/c2/settle"] = gate; fake.refuse["/api/chats/c2/settle"] = 500
        val r = repo(holdMs = 100)
        r.refresh()
        r.put(r.state.value.items.first { it.id == "c2" }, null, "Settled")
        until("the first settle to be on its way") { fake.changing().any { "c2/settle" in it } }
        r.put(r.state.value.items.first { it.id == "c5" }, null, "Settled")
        Thread.sleep(100)
        gate.countDown()
        until("the second settle") { fake.changing().any { "c5/settle" in it } }
        // The server refused the first: its row must come back.
        val end = System.currentTimeMillis() + 5_000
        // The second call was seen by the server, but its answer may still be on the way: its row stays hidden until then.
        while ((r.state.value.items.none { it.id == "c2" } || r.state.value.hidden.isNotEmpty()) && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("the refused row is back in the list", r.state.value.items.any { it.id == "c2" })
        assertEquals("nothing is hidden for good", emptySet<String>(), r.state.value.hidden)
    }

    @Test fun `an approval of a chat that was just settled still shows and counts`() = runBlocking {
        seed()
        val r = repo(holdMs = 60_000)
        r.refresh()
        r.put(r.state.value.items.first { it.id == "c2" }, null, "Settled")
        // The chat goes on and asks for something while its row is put away.
        fake.items["personal"] = fake.items["personal"]!!.dropLast(2) + approvalRow(chat("c2", "Seed order", "personal", "needs_you", "approval"), "a9", "ls beans")
        r.refresh()
        assertEquals(listOf("a1", "a2", "a9"), r.state.value.items.map { it.id })
        assertEquals(3, r.state.value.needsYou)
    }

    @Test fun `after a switch the other profile's rows are gone before anything is asked`() = runBlocking {
        seed()
        val r = repo(holdMs = 60_000)
        r.refresh()
        r.put(r.state.value.items.first { it.id == "c2" }, null, "Settled")
        // A server that takes its time with the held settle.
        val gate = java.util.concurrent.CountDownLatch(1)
        fake.slow["/api/chats/c2/settle"] = gate; fake.slow["/api/inbox"] = gate
        profile = "work"
        val job = scope.launch { r.reload() }
        try {
            val end = System.currentTimeMillis() + 3_000
            while (r.state.value.profile != "work" && System.currentTimeMillis() < end) Thread.sleep(10)
            assertEquals("work", r.state.value.profile)
            assertTrue("nothing of Personal is left", r.state.value.items.isEmpty())
            until("the held settle") { fake.changing().isNotEmpty() }
            assertEquals(listOf("POST /api/chats/c2/settle?profile=personal"), fake.changing())
        } finally { gate.countDown() }
        job.join()
        assertEquals(listOf("w1", "w2"), r.state.value.items.map { it.id })
    }

    @Test fun `a chat of another profile that changed never enters the chat list`() = runBlocking {
        seed()
        val index = dev.dickey.hearth.data.ServerChatIndex(api, frames, connected, scope)
        until("the index to listen") { frames.subscriptionCount.value > 0 }
        assertTrue(index.refresh())
        val before = index.chats.value.map { it.id }
        fun changed(c: kotlinx.serialization.json.JsonObject) = frames.tryEmit(Frame("chats.changed", null, null, buildJsonObject { put("type", "chats.changed"); put("change", "read"); put("chat", c) }))
        // The server sends this to every connection: here a settle in Work that lands after the switch to Personal.
        changed(chat("w2", "Hiring notes", "work", null))
        changed(chat("c8", "Gutter repair", "personal", "working"))
        until("Personal's own news") { index.chats.value.any { it.id == "c8" } }
        assertEquals(before.toSet() + "c8", index.chats.value.map { it.id }.toSet())
    }

    @Test fun `a reply that lands while the bar is up drops the settle, a snooze still goes`() = runBlocking {
        seed()
        val r = repo(holdMs = 700)
        r.refresh()
        val done = r.state.value.items.first { it.id == "c2" }
        r.put(done, null, "Settled")
        // A new reply: the row is about something else now.
        fun news(since: Long) { fake.items["personal"] = fake.items["personal"]!!.map { if (it["id"].toString() == "\"c2\"") row(chat("c2", "Seed order", "personal", "unseen", since = since, preview = "One packet is missing")) else it } }
        news(T0 + 60_000)
        r.refresh()
        assertNull("the bar goes", r.state.value.held)
        assertTrue("the row is back", r.state.value.items.any { it.id == "c2" })
        Thread.sleep(1_000)
        assertEquals("nobody read that reply", emptyList<String>(), fake.changing())
        // The push alone is enough: it comes before the list is read again.
        val again = repo(holdMs = 60_000)
        again.refresh()
        again.put(again.state.value.items.first { it.id == "c2" }, null, "Settled")
        frames.tryEmit(Frame("chats.changed", null, null, buildJsonObject { put("type", "chats.changed"); put("chat", chat("c2", "Seed order", "personal", "unseen", since = T0 + 120_000)) }))
        until("the settle to be dropped") { again.state.value.held == null }
        // A snooze is about the time, not about what was read.
        r.refresh()
        r.put(r.state.value.items.first { it.id == "c2" }, T0 + 7_200_000, "Snoozed until 6 PM")
        news(T0 + 180_000)
        r.refresh()
        assertNotNull(r.state.value.held)
        r.flush()
        assertEquals(1, fake.changing().size)
    }

    @Test fun `a server that is ill keeps the Inbox and its copy`() = runBlocking {
        seed()
        repo().refresh()
        for (code in listOf(401, 500, 503)) {
            fake.refuse["/api/inbox"] = code
            val r = repo()
            r.restore()
            assertFalse(r.refresh())
            assertTrue(r.state.value.available); assertTrue(r.state.value.offline)
            assertNotNull(InboxCache(dir).load(up.address, "personal"))
        }
    }

    @Test fun `what is said of another profile's chat is known by its id only, without a title`() = runBlocking {
        seed()
        val index = dev.dickey.hearth.data.ServerChatIndex(api, frames, connected, scope)
        until("the index to listen") { frames.subscriptionCount.value > 0 }
        frames.tryEmit(Frame("chats.changed", null, null, buildJsonObject { put("type", "chats.changed"); put("chat", chat("w1", "Quarter numbers", "work", "needs_you", "failed", preview = "Numbers")) }))
        until("the mark") { index.elsewhere.value["w1"]?.inbox?.failed == true }
        val c = index.elsewhere.value["w1"]!!
        assertEquals("work", c.profileId); assertEquals("", c.title); assertEquals("", c.preview)
        assertTrue(index.chats.value.isEmpty())
    }
}
