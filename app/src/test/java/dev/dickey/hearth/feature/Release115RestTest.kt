package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.data.CommandsRepository
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.ProfileEngines
import dev.dickey.hearth.data.ProfilesRepository
import dev.dickey.hearth.data.ServerChatIndex
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.feature.chat.SlashCommands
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

    /** The real catalogue plus one entry this app can't run (a newer server may add some). */
    private fun catalogueWithUnknown() = Release115SlashTest.fixture("commands-claude.json")
        .replaceFirst("\"commands\": [", "\"commands\": [{\"name\":\"teleport\",\"aliases\":[],\"description\":\"Not for this app\",\"source\":\"hearth\",\"run\":\"warp\",\"target\":\"elsewhere\"},")

    @Test fun `the catalogue is asked for the profile and chat, and what the app can't run is hidden`() = runBlocking {
        server.enqueue(json(catalogueWithUnknown()))
        val repo = CommandsRepository(api)
        val list = repo.load("work", "c1")
        val r = server.takeRequest()
        assertEquals("/api/commands", r.url.encodedPath)
        assertEquals("work", r.url.queryParameter("profile")); assertEquals("c1", r.url.queryParameter("chat"))
        assertEquals("Bearer tok", r.headers["Authorization"])
        assertTrue("review" in names(list)); assertFalse("teleport" in names(list))
        assertEquals(list, repo.commandsFor("work"))
    }

    @Test fun `a chat whose profile isn't known asks with the chat alone`() = runBlocking {
        server.enqueue(json(Release115SlashTest.fixture("commands-claude.json")))
        val repo = CommandsRepository(api)
        val list = repo.load(null, "c7")
        val r = server.takeRequest()
        assertNull("no guessed profile", r.url.queryParameter("profile")); assertEquals("c7", r.url.queryParameter("chat"))
        assertEquals(list, repo.commandsFor(null, "c7"))
        assertEquals("kept apart from the server default", SlashCommands.BUILTIN, repo.commandsFor(null))
        server.enqueue(json(Release115SlashTest.fixture("panel-status.json")))
        repo.panel("status", null, "c7")
        val p = server.takeRequest()
        assertNull(p.url.queryParameter("profile")); assertEquals("c7", p.url.queryParameter("chat"))
        server.enqueue(json(Release115SlashTest.fixture("models-claude.json")))
        val profiles = ProfilesRepository(api, settings, scope)
        profiles.loadModelsFor(null, "c7")
        val m = server.takeRequest()
        assertNull(m.url.queryParameter("profile")); assertEquals("c7", m.url.queryParameter("chat"))
        assertEquals("opus", profiles.modelsFor(profiles.state.value, null, "c7", ProfileEngines.CLAUDE).first().id)
    }

    @Test fun `panels are asked with the phone's time zone`() = runBlocking {
        server.enqueue(json(Release115SlashTest.fixture("panel-usage.json")))
        CommandsRepository(api) { "Europe/Lisbon" }.panel("usage", "work", "c1").getOrThrow()
        assertEquals("Europe/Lisbon", server.takeRequest().url.queryParameter("tz"))
        server.enqueue(json(Release115SlashTest.fixture("panel-usage.json")))
        CommandsRepository(api).panel("usage", "work", "c1").getOrThrow()
        assertEquals("by default the system zone", java.util.TimeZone.getDefault().id, server.takeRequest().url.queryParameter("tz"))
    }

    @Test fun `switching a profile's engine reads its model list again`() = runBlocking {
        server.enqueue(json("""{"profile":{"id":"work","name":"Work","engine":"claude-code","model":{"provider":"claude-code","modelId":"opus"}}}"""))
        server.enqueue(json(Release115SlashTest.fixture("models-claude.json")))
        val repo = ProfilesRepository(api, settings, scope)
        assertTrue(repo.setEngine("work", ProfileEngines.CLAUDE))
        assertEquals("PATCH", server.takeRequest().method)
        val r = server.takeRequest()
        assertEquals("/api/models", r.url.encodedPath); assertEquals("work", r.url.queryParameter("profile"))
        assertEquals(listOf("opus", "sonnet", "haiku", "fable", "opusplan"), repo.state.value.profileModels["work"]?.map { it.id })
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
        assertEquals(listOf("opus", "sonnet", "haiku", "fable", "opusplan"), m.map { it.id })
        assertNull("null = not tried yet", m.first { it.id == "haiku" }.available)
        assertEquals(200_000L, m.first { it.id == "haiku" }.contextWindow)
        val fable = m.first { it.id == "fable" }
        assertEquals(false, fable.available); assertEquals("This model is not available on your plan", fable.reason); assertEquals(1_000_000L, fable.contextWindow)
        assertEquals("Opus plans, Sonnet does the work", m.first { it.id == "opusplan" }.description)
        server.enqueue(json("""{"models":[{"id":"opus","name":"Claude Opus","provider":"claude-code"}]}"""))
        assertNull("no field = unknown", api.models(profile = "work").single().available)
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
        assertEquals("Usage", p.title); assertTrue(p.text.startsWith("Session (5 h): 37% · resets Thu 9:00"))
        assertNotNull(Ui18.parse("", p.ui.toString()))
    }

    @Test fun `the status panel's ui parses too`() = runBlocking {
        server.enqueue(json(Release115SlashTest.fixture("panel-status.json")))
        val p = CommandsRepository(api).panel("status", "work", "c1").getOrThrow()
        assertEquals("Status", p.title); assertTrue(p.text.startsWith("Engine: Claude Code"))
        assertNotNull(Ui18.parse("", p.ui.toString()))
    }

    @Test fun `a panel without ui still has its text, and a missing panel says so`() = runBlocking {
        server.enqueue(json("""{"text":"Claude Code 2.1 · Opus · effort high"}"""))
        server.enqueue(MockResponse.Builder().code(404).body("404 Not Found").build())
        server.enqueue(json("""{"error":"not_found","message":"unknown chat"}""", 404))
        val repo = CommandsRepository(api)
        val p = repo.panel("status", "work", null).getOrThrow()
        assertEquals("Status", p.title); assertNull(p.ui); assertEquals("Claude Code 2.1 · Opus · effort high", p.text)
        assertNull(server.takeRequest().url.queryParameter("chat"))
        assertEquals("an older server without the route", "This server has no status panel", repo.panel("status", "work", null).exceptionOrNull()?.message)
        assertEquals("the server doesn't know the chat", "Status isn't available for this chat", repo.panel("status", "work", "c404").exceptionOrNull()?.message)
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
