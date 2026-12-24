package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.ProfilesRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.model.Profile
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.ShellMode
import dev.dickey.hearth.net.ProfileException
import dev.dickey.hearth.net.ProfilesApi
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 1.9: profiles against the contract's answers (a local stub, never a real server). */
class Release19Test {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer().apply { start() }
    private val cfg = ServerConfig(server.url("/").toString(), "tok")
    private val api = ProfilesApi(OkHttpClient()) { cfg }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val settings by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox()) }
    private val repo by lazy { ProfilesRepository(api, settings, scope) }
    @After fun stop() { server.close(); scope.cancel() }

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
    private val list = """{"profiles":[
        {"id":"personal","name":"Personal","icon":"home","template":"personal","archived":false,"active":true,"engine":"durable","model":null,"thinking":null,"autocompactPercent":null,"permissions":{"shell":"full","files":true,"devices":true,"weather":true,"web":true},"knowledgeDirs":[],"notifications":{"enabled":true},"topicCount":2},
        {"id":"work","name":"Work","icon":"briefcase","template":"work","archived":false,"active":false,"engine":"durable","model":{"provider":"p","modelId":"m1"},"thinking":"high","autocompactPercent":75,"permissions":{"shell":"workspace","files":true,"devices":false,"weather":false,"web":true},"knowledgeDirs":["/a/b"],"notifications":{"enabled":true,"quietHours":{"from":"22:00","to":"07:00"}},"topicCount":0}],
        "active":"personal","activeTopic":"s-new"}"""

    @Test fun `profiles parse with permissions model autocompact and quiet hours`() = runBlocking {
        server.enqueue(json(list))
        val l = api.list()
        assertEquals("personal", l.active); assertEquals("s-new", l.activeTopic)
        val work = l.profiles[1]
        assertEquals(ShellMode.Workspace, work.permissions.shell); assertFalse(work.permissions.devices)
        assertEquals("m1", work.model?.modelId); assertEquals(75, work.autocompact); assertEquals("22:00", work.notifications.quiet?.from)
        assertEquals(Profile.DEFAULT_AUTOCOMPACT, l.profiles[0].autocompact)                 // null = the default, 80
        assertEquals("Bearer tok", server.takeRequest().headers["Authorization"])
    }

    @Test fun `a patch sends only what changed and an engine error keeps its code`() = runBlocking {
        server.enqueue(json("""{"profile":{"id":"work","name":"Work","autocompactPercent":60}}"""))
        val p = api.patch("work", buildJsonObject { put("autocompactPercent", 60) })
        assertEquals(60, p.autocompactPercent)
        val r = server.takeRequest(); assertEquals("PATCH", r.method); assertEquals("/api/profiles/work", r.url.encodedPath); assertEquals("""{"autocompactPercent":60}""", r.body!!.utf8())
        server.enqueue(json("""{"error":"engine_unavailable","message":"Claude Code is not set up"}""", 409))
        try { api.patch("work", buildJsonObject { put("engine", "claude-code") }); fail() } catch (e: ProfileException) { assertEquals("engine_unavailable", e.code); assertEquals("Claude Code is not set up", e.message); assertEquals(409, e.status) }
    }

    @Test fun `a new topic returns the session to attach and the timeline pages back`() = runBlocking {
        server.enqueue(json("""{"profile":{"id":"personal","name":"Personal"},"topic":{"sessionId":"s-9","startedAt":"2026-12-19T10:00:00Z","title":null},"session":{"id":"s-9"}}"""))
        assertEquals("s-9", api.newTopic("personal"))
        assertEquals("/api/profiles/personal/topics", server.takeRequest().url.encodedPath)
        server.enqueue(json("""{"profile":{"id":"personal"},"topics":[{"sessionId":"s-2","startedAt":"2026-12-18T10:00:00Z","title":"Trip","entries":[{"type":"message","id":"e1","timestamp":"2026-12-18T10:00:01Z","message":{"role":"user","timestamp":1,"content":"hi"}}]}],"nextBefore":"s-2"}"""))
        val page = api.timeline("personal", 3, "s-9")
        assertEquals("s-2", page.nextBefore); assertEquals("Trip", page.topics[0].title); assertEquals(1, page.topics[0].entries.size)
        val r = server.takeRequest(); assertEquals("3", r.url.queryParameter("limit")); assertEquals("s-9", r.url.queryParameter("before"))
    }

    @Test fun `a server without profiles is reported as such and costs nothing`() = runBlocking {
        server.enqueue(json("""{"error":"not_found"}""", 404).let { MockResponse.Builder().code(404).body("not found").build() })
        assertFalse(repo.refresh()); assertEquals(false, repo.state.value.available)
        server.enqueue(MockResponse.Builder().code(404).body("not found").build())                 // it asks once more, and is told the same
        assertNull(repo.newTopic())
    }

    @Test fun `the conversation to be on follows the server's active topic only when the saved one is not in it`() = runBlocking {
        server.enqueue(json(list)); server.enqueue(json("""{"topics":[{"sessionId":"s-new"},{"sessionId":"s-old"}]}"""))
        assertNull("saved is a topic of the active profile: keep it", repo.target("s-old"))
        server.enqueue(json(list)); server.enqueue(json("""{"topics":[{"sessionId":"s-new"}]}"""))
        assertEquals("s-new", repo.target("s-elsewhere"))
        server.enqueue(json(list)); server.enqueue(json("""{"topics":[]}"""))
        assertNull("an empty list proves nothing: keep it", repo.target("s-x"))
        server.enqueue(json(list))
        assertEquals("s-new", repo.target(null))
    }

    @Test fun `switching profiles sets the active one and returns its topic`() = runBlocking {
        server.enqueue(json("""{"active":"work"}""")); server.enqueue(json(list.replace("\"active\":\"personal\"", "\"active\":\"work\"").replace("s-new", "s-work")))
        assertEquals("s-work", repo.activate("work"))
        val r = server.takeRequest(); assertEquals("PUT", r.method); assertEquals("/api/profiles/active", r.url.encodedPath); assertEquals("""{"id":"work"}""", r.body!!.utf8())
        assertEquals("work", repo.state.value.current?.id)
    }

    @Test fun `earlier topics show folded with their titles and open on tap`() {
        fun topic(text: String) = TranscriptReducer.fromEntries(listOf(parseObject("""{"type":"message","id":"e","timestamp":"2026-12-18T10:00:01Z","message":{"role":"user","timestamp":5,"content":"$text"}}""")!!))
        val now = TranscriptReducer.fromEntries(listOf(parseObject("""{"type":"message","id":"n","timestamp":"2026-12-19T10:00:01Z","message":{"role":"user","timestamp":9,"content":"today"}}""")!!))
        val h = listOf(topic("trip"), topic("taxes"))
        val closed = ChatLogic.rows(now, null, emptySet(), h, titles = listOf("Trip", "Taxes"), more = true)
        assertEquals(listOf("more-earlier", "earlier:0", "earlier:1"), closed.take(3).map { it.key })
        assertEquals(listOf("Trip", "Taxes"), closed.filterIsInstance<Row.Earlier>().map { it.title }); assertTrue(closed.filterIsInstance<Row.Earlier>().none { it.open })
        assertTrue("the current topic starts with its divider", closed.any { it is Row.Fresh && it.key == "fresh" })
        val open = ChatLogic.rows(now, null, setOf("earlier:1"), h, titles = listOf("Trip", "Taxes"))
        assertTrue(open.size > closed.size - 1)                                                       // the opened topic adds its turns
        assertTrue(open.filterIsInstance<Row.Earlier>()[1].open)
        // Without titles (an older server) the old behaviour stays: everything shown, no folded rows.
        assertTrue(ChatLogic.rows(now, null, emptySet(), h).none { it is Row.Earlier })
    }
}
