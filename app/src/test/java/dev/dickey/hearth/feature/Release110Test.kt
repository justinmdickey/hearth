package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.ProfilesRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.feature.profiles.ModelFormat
import dev.dickey.hearth.feature.profiles.providerStatus
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.ProviderInfo
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ProfilesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 1.10: providers, the model list and picking a model, against the contract's answers (a local stub). */
class Release110Test {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer().apply { start() }
    private val cfg = ServerConfig(server.url("/").toString(), "tok")
    private val api = ProfilesApi(OkHttpClient()) { cfg }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val settings by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox()) }
    private val repo by lazy { ProfilesRepository(api, settings, scope) }
    @After fun stop() { server.close(); scope.cancel() }
    private fun take() = server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS) ?: throw AssertionError("no request arrived")
    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private val providers = """{"providers":[
      {"id":"llm-collective","name":"LLM Collective","kind":"openai","configured":true,"enabled":true,"modelCount":3,"status":"ok","error":null,"keyHint":"…a1b2"},
      {"id":"openrouter","name":"OpenRouter","kind":"openai","configured":false,"enabled":true,"modelCount":0,"status":"no_key","error":null,"keyHint":null}]}"""

    @Test(timeout = 20000) fun `providers parse with status and only a key hint`() = runBlocking {
        server.enqueue(json(providers))
        val l = api.providers()
        assertEquals(listOf("LLM Collective", "OpenRouter"), l.map { it.name })
        assertEquals("…a1b2", l[0].keyHint); assertNull(l[1].keyHint); assertEquals("no_key", l[1].status)
        assertEquals("OK", providerStatus(l[0])); assertEquals("No key", providerStatus(l[1]))
        assertEquals("Off", providerStatus(l[0].copy(enabled = false))); assertEquals("quota gone", providerStatus(l[0].copy(status = "error", error = "quota gone")))
    }

    @Test(timeout = 20000) fun `saving a key sends it once and the state keeps only the hint`() = runBlocking {
        server.enqueue(json(providers)); repo.loadProviders(); take()
        server.enqueue(json("""{"id":"openrouter","name":"OpenRouter","configured":true,"enabled":true,"modelCount":312,"status":"ok","error":null,"keyHint":"…9f3c"}"""))
        server.enqueue(json("""{"models":[]}"""))
        assertTrue(repo.setProvider("openrouter", apiKey = "sk-or-SECRET-9f3c"))
        val r = take(); assertEquals("PUT", r.method); assertEquals("/api/providers/openrouter", r.url.encodedPath); assertEquals("""{"apiKey":"sk-or-SECRET-9f3c"}""", r.body!!.utf8())
        val p = repo.state.value.providers.single { it.id == "openrouter" }
        assertEquals("…9f3c", p.keyHint); assertFalse(p.toString().contains("SECRET"))
        server.enqueue(json("""{"id":"openrouter","name":"OpenRouter","configured":false,"enabled":false,"modelCount":0,"status":"no_key","keyHint":null}""")); server.enqueue(json("""{"models":[]}"""))
        take()                                                                       // the model list read after the first save
        repo.setProvider("openrouter", enabled = false); assertEquals("""{"enabled":false}""", take().body!!.utf8().also { take() })
    }

    @Test(timeout = 20000) fun `models carry window price and image input, and a refresh asks for it`() = runBlocking {
        server.enqueue(json("""{"models":[
          {"id":"q","name":"Qwen","provider":"llm-collective","input":["text","image"],"contextWindow":262144,"cost":{"input":0,"output":0}},
          {"id":"anthropic/c","name":"Claude","provider":"openrouter","input":["text"],"contextWindow":1000000,"cost":{"input":3,"output":15}},
          {"id":"l","name":"Llama","provider":"openrouter","input":["text"],"contextWindow":131072,"cost":{"input":0.35,"output":0.4}},
          {"id":"n","name":"NoPrice","provider":"openrouter","contextWindow":8000}]}"""))
        val m = api.models(refresh = true)
        assertEquals("1", take().url.queryParameter("refresh"))
        assertTrue(m[0].images); assertTrue(m[0].free); assertFalse(m[1].images)
        assertEquals(listOf("262K · Free", "1M · \$3 / \$15 per M", "131K · \$0.35 / \$0.4 per M", "8K"), m.map { ModelFormat.line(it) })
    }

    @Test(timeout = 20000) fun `picking a model posts it to the conversation, remembers it, and can become the profile default`() = runBlocking {
        server.enqueue(json("""{"provider":"openrouter","modelId":"anthropic/c"}"""))
        assertTrue(repo.chooseModel("sess-1", ModelRef("openrouter", "anthropic/c")))
        val r = take(); assertEquals("POST", r.method); assertEquals("/api/sessions/sess-1/model", r.url.encodedPath); assertEquals("""{"provider":"openrouter","modelId":"anthropic/c"}""", r.body!!.utf8())

        server.enqueue(json("""{}""")); repo.chooseModel("sess-1", ModelRef("llm-collective", "q"))
        assertEquals(listOf("llm-collective|q", "openrouter|anthropic/c"), settings.recentModels.first())          // newest first, no repeats
        take()
        server.enqueue(json("""{"profile":{"id":"work","name":"Work"}}""")); server.enqueue(json("""{"profiles":[],"active":null,"activeTopic":null}"""))
        repo.makeDefault("work", ModelRef("openrouter", "anthropic/c"))
        val p = take(); assertEquals("PATCH", p.method); assertEquals("/api/profiles/work", p.url.encodedPath); assertEquals("""{"model":{"provider":"openrouter","modelId":"anthropic/c"}}""", p.body!!.utf8())
    }

    @Test(timeout = 20000) fun `a failed switch keeps the old model and says why`() = runBlocking {
        server.enqueue(json("""{"error":"not_found","message":"no such model"}""", 404))
        assertFalse(repo.chooseModel("s", ModelRef("x", "y"))); assertEquals("no such model", repo.state.value.error); assertTrue(settings.recentModels.first().isEmpty())
    }

    @Test(timeout = 20000) fun `names are short for the bar and search finds by name id or provider`() {
        assertEquals("Claude Sonnet 5.5", ModelFormat.short("Claude Sonnet 5.5", "x"))
        assertEquals("claude-sonnet-5-5", ModelFormat.short(null, "anthropic/claude-sonnet-5-5"))
        assertEquals("A very long model…", ModelFormat.short("A very long model name indeed", null)); assertNull(ModelFormat.short(null, null))
        val ms = listOf(ModelInfo("a/qwen", "Qwen", "llm-collective", 1), ModelInfo("b", "Llama", "openrouter", 1))
        assertEquals(listOf("Qwen"), ModelFormat.search(ms, " QWEN ").map { it.name }); assertEquals(listOf("Llama"), ModelFormat.search(ms, "router").map { it.name }); assertEquals(2, ModelFormat.search(ms, "").size)
    }
}

/** 1.11: custom providers, auto-fetched lists, unknown windows. */
class Release111Test {
    private val server = MockWebServer().apply { start() }
    private val cfg = ServerConfig(server.url("/").toString(), "tok")
    private val api = ProfilesApi(OkHttpClient()) { cfg }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @get:Rule val tmp = TemporaryFolder()
    private val settings by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox()) }
    private val repo by lazy { ProfilesRepository(api, settings, scope) }
    @After fun stop() { server.close(); scope.cancel() }
    private fun take() = server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS) ?: throw AssertionError("no request arrived")
    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
    private val custom = """{"id":"my-box","name":"My box","kind":"openai","baseUrl":"http://box.local/v1","builtin":false,"fetchedAt":"2026-12-19T10:00:00Z","configured":true,"enabled":true,"modelCount":2,"status":"ok","keyHint":null}"""

    @Test(timeout = 20000) fun `a custom provider is created with name address and optional key`() = runBlocking {
        server.enqueue(json(custom, 201))
        val p = api.createProvider("My box", "http://box.local/v1")
        val r = take(); assertEquals("POST", r.method); assertEquals("/api/providers", r.url.encodedPath); assertEquals("""{"name":"My box","baseUrl":"http://box.local/v1"}""", r.body!!.utf8())
        assertFalse(p.builtin); assertEquals("http://box.local/v1", p.baseUrl); assertEquals("2026-12-19T10:00:00Z", p.fetchedAt)
        server.enqueue(json(custom, 201)); api.createProvider("My box", "http://box.local/v1", "k1")
        assertEquals("""{"name":"My box","baseUrl":"http://box.local/v1","apiKey":"k1"}""", take().body!!.utf8())
    }

    @Test(timeout = 20000) fun `edit sends name and address, delete is a DELETE and a built-in refusal keeps its message`() = runBlocking {
        server.enqueue(json(custom)); api.putProvider("my-box", name = "Box", baseUrl = "http://b/v1")
        assertEquals("""{"name":"Box","baseUrl":"http://b/v1"}""", take().body!!.utf8())
        server.enqueue(MockResponse.Builder().code(204).build()); api.deleteProvider("my-box")
        val d = take(); assertEquals("DELETE", d.method); assertEquals("/api/providers/my-box", d.url.encodedPath)
        server.enqueue(json("""{"error":"builtin","message":"built-in providers cannot be deleted"}""", 409))
        assertFalse(repo.deleteProvider("openrouter")); assertEquals("built-in providers cannot be deleted", repo.state.value.error)
    }

    @Test(timeout = 20000) fun `refresh asks the server to fetch now and takes its list`() = runBlocking {
        server.enqueue(json("""{"models":[{"id":"a","name":"A","provider":"my-box"}],"cachedAt":"x"}""")); server.enqueue(json("""{"providers":[$custom]}"""))
        assertTrue(repo.refreshModels())
        val r = take(); assertEquals("/api/models/refresh", r.url.encodedPath); assertEquals(listOf("A"), repo.state.value.models.map { it.name })
        assertEquals("my-box", repo.state.value.providers.single().id)
    }

    @Test fun `an unknown window shows a dash, and fetched time reads plainly`() {
        assertEquals("— · Free", ModelFormat.line(ModelInfo("a", "A", "p", null, costIn = 0.0, costOut = 0.0)))
        val now = java.time.Instant.parse("2026-12-19T12:00:00Z").toEpochMilli()
        assertEquals("12 min ago", ModelFormat.ago("2026-12-19T11:48:00Z", now)); assertEquals("3 h ago", ModelFormat.ago("2026-12-19T09:00:00Z", now))
        assertEquals("just now", ModelFormat.ago("2026-12-19T12:00:00Z", now)); assertEquals("never", ModelFormat.ago(null, now))
        assertEquals("2 models · fetched never", dev.dickey.hearth.feature.profiles.providerFetched(ProviderInfo("x", "X", true, true, 2, "ok", null, null)))
    }

    @Test fun `the delete warning names the profiles that default to its models`() {
        fun w(p: String, l: List<String>) = dev.dickey.hearth.feature.profiles.deleteWarning(p, l)
        assertTrue(w("X", emptyList()).startsWith("Its models leave the list"))
        assertTrue(w("X", listOf("Work")).startsWith("Work defaults to one of its models"))
        assertTrue(w("X", listOf("Work", "Homelab")).startsWith("Work and Homelab default to its models"))
        assertTrue(w("X", listOf("A", "B", "C")).startsWith("A, B and C default"))
        assertTrue(dev.dickey.hearth.feature.profiles.validUrl("http://box.local/v1")); assertFalse(dev.dickey.hearth.feature.profiles.validUrl("ftp://x")); assertFalse(dev.dickey.hearth.feature.profiles.validUrl("box.local"))
    }
}
