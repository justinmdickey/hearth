package dev.dickey.hearth.data

import dev.dickey.hearth.feature.chat.SlashCommands
import dev.dickey.hearth.feature.library.FilesMerge
import dev.dickey.hearth.feature.profiles.ThinkingLevels
import dev.dickey.hearth.model.ArtifactItem
import dev.dickey.hearth.model.FileItem
import dev.dickey.hearth.model.LibSort
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.Profile
import dev.dickey.hearth.net.ChatParse
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.ChatsException
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.parseObject as parseObjectOrNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.launch
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** 1.13: the chats contract (hearth-113-contract.md) as the app reads it, against a fake server that returns the contract's shapes. */
private fun parseObject(s: String) = parseObjectOrNull(s)!!

@OptIn(ExperimentalCoroutinesApi::class)
class Release113ChatsTest {
    private val chatJson = """{"id":"c1","title":"Tax list","titleSource":"model","profile":"personal","kind":"chat","pinned":true,"unread":true,"lastReadAt":null,
        "createdAt":1000,"updatedAt":2000,"preview":"On the tax list.","previewRole":"assistant","model":{"provider":"p","modelId":"m"},"automationId":null,"messageCount":4,"deletedAt":null}"""

    @Test fun `a chat object is read the way the contract writes it`() {
        val c = ChatParse.chat(parseObject(chatJson))!!
        assertEquals("c1", c.id); assertEquals("Tax list", c.title); assertTrue(c.pinned); assertTrue(c.unread); assertEquals(2000L, c.lastAt)
        assertEquals("personal", c.profileId); assertEquals(ChatKind.Chat, c.kind); assertEquals("m", c.model?.modelId); assertNull(c.deletedAt)
    }

    @Test fun `running is read from the server, absent means idle`() {
        assertTrue(ChatParse.chat(parseObject("""{"id":"r","title":"t","running":true}"""))!!.running)
        assertTrue(!ChatParse.chat(parseObject("""{"id":"r","title":"t"}"""))!!.running)
    }

    @Test fun `kinds and tombstones`() {
        val a = ChatParse.chat(parseObject("""{"id":"a","title":"Morning","kind":"auto","automationId":"x","updatedAt":5}"""))!!
        assertEquals(ChatKind.Auto, a.kind); assertEquals("x", a.automationId)
        assertEquals(ChatKind.Live, ChatParse.chat(parseObject("""{"id":"l","title":"t","kind":"live"}"""))!!.kind)
        assertEquals(9L, ChatParse.chat(parseObject("""{"id":"d","title":"t","deletedAt":9}"""))!!.deletedAt)
        assertNull(ChatParse.chat(parseObject("""{"title":"no id"}""")))
    }

    @Test fun `a search hit keeps the server's spans`() {
        val h = ChatParse.hit(parseObject("""{"chatId":"c1","chatTitle":"Tax list","profile":"personal","kind":"chat","messageId":"e9","role":"assistant","ts":7,
            "snippet":"…the tax list is due","ranges":[[5,8]],"match":"message"}"""))!!
        assertEquals("e9", h.messageId); assertEquals(listOf(5 until 8), h.ranges); assertFalse(h.titleMatch)
        assertTrue(ChatParse.hit(parseObject("""{"chatId":"c","chatTitle":"Tax","snippet":"Tax","ranges":[[0,3]],"match":"title","messageId":null}"""))!!.titleMatch)
    }

    @Test fun `an approval log line`() {
        val e = ChatParse.approval(parseObject("""{"id":"1","chatId":"c","chatTitle":"T","messageId":null,"tool":"bash","what":"run a command","where":"rm -r x","risk":"destructive","result":"deny","by":"app","askedAt":1,"decidedAt":2}"""))!!
        assertEquals("deny", e.result); assertEquals("rm -r x", e.where); assertEquals(2L, e.decidedAt)
    }

    @Test fun `profile permission levels and a model's thinking levels`() {
        val p = Profile.of(parseObject("""{"id":"w","name":"Work","permissions":{"shell":"full","files":true,"devices":true,"weather":true,"web":true},"ask":["web"],"permissionLevels":{"shell":"allow","files":"allow","devices":"off","weather":"allow","web":"ask"}}"""))!!
        assertEquals("ask", p.levels["web"]); assertEquals("off", p.levels["devices"])
        // An older server sends none: the page falls back to the 1.9 switches.
        assertTrue(Profile.of(parseObject("""{"id":"w","name":"Work"}"""))!!.levels.isEmpty())
        val m = ModelInfo("m", "M", "p", null, thinkingLevels = listOf("low", "medium", "high"), reasoning = true)
        assertEquals(listOf("low", "medium", "high"), ThinkingLevels.of(m))
        assertTrue("a model that does not think has no control", ThinkingLevels.of(ModelInfo("n", "N", "p", null, thinkingLevels = listOf("off"))).size <= 1)
        assertEquals(listOf("off", "high"), ThinkingLevels.of(ModelInfo("r", "R", "p", null, reasoning = true)))
        assertEquals("low", ThinkingLevels.nearest(listOf("low", "medium", "high"), "minimal"))
        assertEquals("medium", ThinkingLevels.nearest(listOf("low", "medium", "high"), "medium"))
        assertEquals("low", ThinkingLevels.nearest(listOf("low", "high"), "medium"))     // a tie goes lower
    }

    // ---- the index against a fake server ----

    private fun index(server: MockWebServer, frames: MutableSharedFlow<Frame>, scope: TestScope): ServerChatIndex {
        val api = ChatsApi(OkHttpClient(), server = { dev.dickey.hearth.model.ServerConfig(server.url("/").toString().trimEnd('/'), "tok") })
        return ServerChatIndex(api, frames, kotlinx.coroutines.flow.emptyFlow(), kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob()))
    }
    private fun ok(body: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()
    private fun resp(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    @Test fun `the list loads, pins and unread come from the server, and a push moves a row`() = runTest(UnconfinedTestDispatcher()) {
        val server = MockWebServer()
        server.enqueue(ok("""{"chats":[$chatJson,{"id":"c2","title":"Trip","kind":"chat","updatedAt":1500,"unread":false}],"nextBefore":null,"unreadCount":1}"""))
        server.start()
        val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 8)
        val idx = index(server, frames, this)
        idx.refresh()
        assertEquals(listOf("c1", "c2"), idx.chats.value.map { it.id }); assertEquals(1, idx.unreadCount.value)
        // chats.changed carries the row: the title changes and the row moves to the top.
        frames.emit(Frame("chats.changed", null, null, parseObject("""{"type":"chats.changed","change":"title","chatId":"c2","chat":{"id":"c2","title":"Trip to Lisbon","kind":"chat","updatedAt":9000}}""")))
        kotlinx.coroutines.yield()
        assertEquals("Trip to Lisbon", idx.chats.value.first().title); assertEquals("c2", idx.chats.value.first().id)
        frames.emit(Frame("chats.changed", null, null, parseObject("""{"type":"chats.changed","change":"purged","chatId":"c2"}""")))
        kotlinx.coroutines.yield()
        assertEquals(listOf("c1"), idx.chats.value.map { it.id })
        server.close()
    }

    @Test fun `delete leaves the list at once and restore brings it back`() = runTest(UnconfinedTestDispatcher()) {
        val server = MockWebServer()
        server.enqueue(ok("""{"chats":[$chatJson],"nextBefore":null,"unreadCount":0}"""))
        server.enqueue(ok("""{"chat":{"id":"c1","title":"Tax list","deletedAt":3000}}"""))
        server.enqueue(ok("""{"chat":{"id":"c1","title":"Tax list","updatedAt":2000}}"""))
        server.start()
        val idx = index(server, MutableSharedFlow(), this)
        idx.refresh()
        idx.delete("c1")
        assertTrue(idx.chats.value.isEmpty())
        idx.restore("c1")
        assertEquals(listOf("c1"), idx.chats.value.map { it.id })
        server.takeRequest(); assertEquals("DELETE", server.takeRequest().method)
        assertEquals("/api/chats/c1/restore", server.takeRequest().target)
        server.close()
    }

    @Test fun `a rename is a user rename on the server and rolls back when refused`() = runTest(UnconfinedTestDispatcher()) {
        val server = MockWebServer()
        server.enqueue(ok("""{"chats":[$chatJson],"nextBefore":null,"unreadCount":0}"""))
        server.enqueue(ok("""{"chat":{"id":"c1","title":"Taxes 2026","titleSource":"user","updatedAt":2000}}"""))
        server.enqueue(resp(400, """{"error":"bad_request","message":"no"}"""))
        server.start()
        val idx = index(server, MutableSharedFlow(), this)
        idx.refresh()
        assertTrue(idx.rename("c1", "  Taxes 2026 "))
        assertEquals("Taxes 2026", idx.chats.value.single().title)
        assertFalse(idx.rename("c1", "x"))
        assertEquals("Taxes 2026", idx.chats.value.single().title)
        assertFalse("an empty title is not a rename", idx.rename("c1", "   "))
        server.takeRequest()
        val body = server.takeRequest().body!!.utf8()
        assertTrue(body, body.contains("\"title\":\"Taxes 2026\""))
        server.close()
    }

    @Test fun `a list asked for before a delete does not bring the chat back`() = runTest(UnconfinedTestDispatcher()) {
        val server = MockWebServer(); val asked = java.util.concurrent.CountDownLatch(1); val let = java.util.concurrent.CountDownLatch(1); val lists = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                if (request.method == "DELETE") return ok("""{"chat":$chatJson}""")
                if (lists.incrementAndGet() == 2) { asked.countDown(); let.await(20, java.util.concurrent.TimeUnit.SECONDS) }
                return ok("""{"chats":[$chatJson],"nextBefore":null,"unreadCount":0}""")
            }
        }
        server.start()
        val idx = index(server, MutableSharedFlow(), this)
        idx.refresh(); assertEquals(listOf("c1"), idx.chats.value.map { it.id })
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val slow = launch { idx.refresh() }
            asked.await(20, java.util.concurrent.TimeUnit.SECONDS); assertTrue(idx.delete("c1"))
            let.countDown(); slow.join()
        }
        assertEquals(emptyList<String>(), idx.chats.value.map { it.id })
        idx.refresh(); assertEquals("a list asked for after it says what is so", listOf("c1"), idx.chats.value.map { it.id })
        server.close()
    }

    @Test fun `create with text sends the first message in one call`() = runTest(UnconfinedTestDispatcher()) {
        val server = MockWebServer()
        server.enqueue(resp(201, """{"chat":{"id":"n1","title":"Plan the trip","updatedAt":5,"messageCount":1},"session":{"id":"n1"}}"""))
        server.enqueue(resp(201, """{"chat":{"id":"n2","title":"New chat","messageCount":0},"session":{"id":"n2"},"draft":true}"""))
        server.start()
        val idx = index(server, MutableSharedFlow(), this)
        val a = idx.create("Plan the trip", "personal")
        assertFalse(a.draft); assertEquals("n1", idx.chats.value.single().id)
        val req = server.takeRequest(); assertEquals("/api/chats", req.target); assertTrue(req.body!!.utf8().contains("\"text\":\"Plan the trip\""))
        val b = idx.create(null, "personal")
        assertTrue("a draft is not listed", b.draft); assertEquals(1, idx.chats.value.size)
        assertFalse(server.takeRequest().body!!.utf8().contains("\"text\""))
        server.close()
    }

    @Test fun `search needs two letters and an old server is reported`() = runTest(UnconfinedTestDispatcher()) {
        val server = MockWebServer()
        server.enqueue(ok("""{"results":[{"chatId":"c1","chatTitle":"Tax list","kind":"chat","messageId":"e1","ts":4,"snippet":"the tax","ranges":[[4,7]],"match":"message"}],"nextBefore":null}"""))
        server.enqueue(resp(404, """{"error":"x"}"""))
        server.start()
        val idx = index(server, MutableSharedFlow(), this)
        assertEquals(emptyList<SearchHit>(), idx.search("t"))
        assertEquals("e1", idx.search("tax")!!.single().messageId)
        assertEquals(1, server.requestCount)
        idx.refresh()
        assertNotNull(idx.problem.value)
        server.close()
    }

    @Test fun `an empty list says nothing until the server gave it, and a search that failed is not one without hits`() = runTest(UnconfinedTestDispatcher()) {
        val server = MockWebServer()
        server.enqueue(resp(503, """{"error":"x"}""")); server.enqueue(ok("""{"chats":[],"nextBefore":null,"unreadCount":0}"""))
        server.enqueue(resp(503, """{"error":"x"}""")); server.enqueue(resp(503, """{"error":"x"}""")); server.enqueue(resp(503, """{"error":"x"}"""))
        server.start()
        val idx = index(server, MutableSharedFlow(), this)
        assertFalse(idx.loaded.value); assertNull(idx.problem.value)
        idx.refresh(); assertFalse(idx.loaded.value); assertNotNull(idx.problem.value)
        idx.refresh(); assertTrue(idx.loaded.value); assertNull(idx.problem.value)
        idx.refresh(); assertTrue("what was loaded stays", idx.loaded.value)
        assertNull(idx.search("tax"))
        idx.reload(); assertFalse("another profile starts again", idx.loaded.value)
        server.close()
    }

    @Test fun `past approvals that could not be read are not none, an older server has none`() = runTest(UnconfinedTestDispatcher()) {
        val server = MockWebServer()
        server.enqueue(resp(503, """{"error":"x"}""")); server.enqueue(ok("""{"entries":[],"nextBefore":null}""")); server.enqueue(resp(404, "")); server.start()
        val idx = index(server, MutableSharedFlow(), this)
        assertNull(idx.approvals()); assertEquals(0, idx.approvals()!!.size); assertEquals(0, idx.approvals()!!.size)
        server.close()
    }

    // ---- pure pieces ----

    @Test fun `drawer groups`() {
        val z = ZoneOffset.UTC; val today = LocalDate.of(2026, 12, 20)
        fun at(d: LocalDate) = d.atTime(12, 0).toInstant(z).toEpochMilli()
        val chats = listOf(
            ChatSummary("p", "Pinned one", pinned = true, lastAt = at(today.minusDays(40))), ChatSummary("t", "Today", lastAt = at(today)), ChatSummary("y", "Yesterday", lastAt = at(today.minusDays(1))),
            ChatSummary("w", "Week", lastAt = at(today.minusDays(4))), ChatSummary("n", "November", lastAt = at(LocalDate.of(2026, 11, 3))), ChatSummary("o", "Old", lastAt = at(LocalDate.of(2025, 3, 3))),
        )
        assertEquals(listOf("Pinned", "Today", "Yesterday", "Previous 7 days", "November", "March 2025"), ChatGroups.group(chats, today, z).map { it.label })
    }

    @Test fun `slash commands are new and compact only`() {
        val b = SlashCommands.BUILTIN
        assertEquals("new", SlashCommands.match("/new", b)?.command?.name); assertEquals("compact", SlashCommands.match("/compact", b)?.command?.name)
        assertNull("/clear is gone", SlashCommands.match("/clear", b))
        assertEquals(listOf("new"), SlashCommands.suggest("/n", b).map { it.name })
    }

    @Test fun `files page merges pages and files, pinned first, with sort`() {
        val pages = listOf(ArtifactItem("a1", "Zeta page", "2026-12-01T00:00:00Z", pinned = false), ArtifactItem("a2", "Alpha page", "2026-12-05T00:00:00Z", pinned = true))
        val files = listOf(FileItem("/f/big.png", "big.png", size = 9_000_000, modified = "2026-12-02T00:00:00Z", mime = "image/png"), FileItem("/f/small.txt", "small.txt", size = 10, modified = "2026-12-09T00:00:00Z", mime = "text/plain"))
        fun names(kind: String, sort: LibSort) = FilesMerge.merge(pages, files, kind, sort).map { when (it) { is ArtifactItem -> it.title; is FileItem -> it.name; else -> "?" } }
        assertEquals(listOf("Alpha page", "small.txt", "big.png", "Zeta page"), names("All", LibSort.Newest))
        assertEquals(listOf("Alpha page", "Zeta page"), names("Pages", LibSort.Name))
        assertEquals(listOf("big.png", "small.txt"), names("Files", LibSort.Size))
        assertEquals(listOf("Alpha page", "big.png", "small.txt", "Zeta page"), names("All", LibSort.Size))
    }
}
