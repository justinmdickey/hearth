package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.data.CommandsRepository
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.ProfilesRepository
import dev.dickey.hearth.data.ServerChatIndex
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.feature.chat.Ui18
import dev.dickey.hearth.model.Profile
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.ProfilesApi
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 1.15 REST: /api/commands, /api/models?profile=, /api/panels/:name, and the effort a new chat is created with. Local stub server, fake data. */
class Release115RestTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer().apply { start() }
    private var cfg: ServerConfig? = ServerConfig(server.url("/").toString(), "tok")
    private val api = ProfilesApi(OkHttpClient()) { cfg }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val settings by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox()) }
    @After fun stop() { runCatching { server.close() }; scope.cancel() }

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
    private fun names(l: List<dev.dickey.hearth.model.CommandEntry>) = l.map { it.name }

    @Test fun `the catalogue is asked for the profile and chat, and what the app can't run is hidden`() = runBlocking {
        server.enqueue(json(Release115SlashTest.fixture("commands-claude.json")))
        val repo = CommandsRepository(api)
        val list = repo.load("work", "c1")
        val r = server.takeRequest()
        assertEquals("/api/commands", r.url.encodedPath)
        assertEquals("work", r.url.queryParameter("profile")); assertEquals("c1", r.url.queryParameter("chat"))
        assertEquals("Bearer tok", r.headers["Authorization"])
        assertTrue("review" in names(list)); assertFalse("teleport" in names(list))
        assertEquals(list, repo.commandsFor("work"))
    }

    @Test fun `an older server without commands gives new and compact`() = runBlocking {
        server.enqueue(json("""{"error":"not_found","message":"no route"}""", 404))
        assertEquals(listOf("new", "compact"), names(CommandsRepository(api).load("work")))
    }

    @Test fun `offline keeps the last good list, or the built-in pair when there is none`() = runBlocking {
        val repo = CommandsRepository(api)
        server.enqueue(json(Release115SlashTest.fixture("commands-claude.json")))
        repo.load("work")
        server.close()
        assertTrue("usage" in names(repo.load("work")))
        assertEquals(listOf("new", "compact"), names(repo.load("personal")))
        assertEquals(listOf("new", "compact"), names(repo.commandsFor("homelab")))
    }

    @Test fun `models are asked for the profile and carry availability`() = runBlocking {
        server.enqueue(json(Release115SlashTest.fixture("models-claude.json")))
        val m = api.models(profile = "work")
        val r = server.takeRequest()
        assertEquals("/api/models", r.url.encodedPath); assertEquals("work", r.url.queryParameter("profile"))
        val opus = m.first { it.id == "opus" }
        assertEquals(true, opus.available); assertEquals("claude-opus-5-5", opus.resolvedModel); assertEquals("Most capable", opus.description)
        assertEquals(listOf("auto", "low", "medium", "high", "xhigh", "max"), opus.thinkingLevels)
        assertNull("null = not tried yet", m.first { it.id == "sonnet" }.available)
        val fable = m.first { it.id == "fable[1m]" }
        assertEquals(false, fable.available); assertEquals("Not on this plan", fable.reason); assertEquals(1_000_000L, fable.contextWindow)
        assertNull("no field = unknown", m.first { it.id == "haiku" }.available)
    }

    @Test fun `without a profile the models call is unchanged`() = runBlocking {
        server.enqueue(json("""{"models":[]}"""))
        api.models()
        assertNull(server.takeRequest().url.queryParameter("profile"))
    }

    @Test fun `an older server ignoring the profile is filtered here for a Claude Code profile`() = runBlocking {
        server.enqueue(json("""{"models":[{"id":"qwen4-35b-a3b","name":"Qwen4","provider":"llm-collective"},{"id":"opus","name":"Opus","provider":"claude-code"},{"id":"sonnet","name":"Sonnet","provider":"claude-code"}]}"""))
        val repo = ProfilesRepository(api, settings, scope)
        repo.loadModelsFor("work")
        val claude = Profile("work", "Work", engine = "claude-code")
        assertEquals(listOf("opus", "sonnet"), repo.modelsFor(repo.state.value, claude).map { it.id })
        val hearth = Profile("work", "Work", engine = "durable")
        assertEquals("a Hearth profile sees the list as before", 3, repo.modelsFor(repo.state.value, hearth).size)
    }

    @Test fun `a panel loads with its text and a ui block the app can draw`() = runBlocking {
        server.enqueue(json(Release115SlashTest.fixture("panel-usage.json")))
        val p = CommandsRepository(api).panel("usage", "work", "c1").getOrThrow()
        val r = server.takeRequest()
        assertEquals("/api/panels/usage", r.url.encodedPath); assertEquals("work", r.url.queryParameter("profile")); assertEquals("c1", r.url.queryParameter("chat"))
        assertEquals("Usage", p.title); assertTrue(p.text.startsWith("Session 37%"))
        assertNotNull(Ui18.parse("", p.ui.toString()))
    }

    @Test fun `a panel without ui still has its text, and a missing panel says so`() = runBlocking {
        server.enqueue(json("""{"text":"Claude Code 2.1 · Opus · effort high"}"""))
        server.enqueue(json("""{"error":"not_found","message":"no such panel"}""", 404))
        val repo = CommandsRepository(api)
        val p = repo.panel("status", "work", null).getOrThrow()
        assertEquals("Status", p.title); assertNull(p.ui); assertEquals("Claude Code 2.1 · Opus · effort high", p.text)
        assertNull(server.takeRequest().url.queryParameter("chat"))
        assertEquals("This server has no status panel", repo.panel("status", "work", null).exceptionOrNull()?.message)
    }

    @Test fun `a new chat is created with the effort picked before the first message`() = runBlocking {
        server.enqueue(json("""{"chat":{"id":"c9","title":"New chat","kind":"chat","updatedAt":1},"draft":false}"""))
        val chats = ChatsApi(OkHttpClient(), server = { cfg })
        val idx = ServerChatIndex(chats, kotlinx.coroutines.flow.emptyFlow(), kotlinx.coroutines.flow.emptyFlow(), scope)
        idx.create("Plan the hedge", "work", null, null, "max")
        val body = parseObject(server.takeRequest().body!!.utf8())!!
        assertEquals("max", body.str("thinking")); assertEquals("Plan the hedge", body.str("text"))
    }
}
