package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.ProfilesRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.model.ServerConfig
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
import dev.dickey.hearth.data.ProfileEngines

/** 1.13.1: switching profiles and the engine choice, against a local stub server. */
class Release1131Test {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer().apply { start() }
    private val cfg = ServerConfig(server.url("/").toString(), "tok")
    private val api = ProfilesApi(OkHttpClient()) { cfg }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val settings by lazy { SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox()) }
    private val repo by lazy { ProfilesRepository(api, settings, scope) }
    @After fun stop() { server.close(); scope.cancel() }

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    @Test fun `switching a profile makes it active and returns the conversation to open`() = runBlocking {
        server.enqueue(json("""{"active":"work"}"""))
        server.enqueue(json("""{"profiles":[{"id":"personal","name":"Personal"},{"id":"work","name":"Work"}],"active":"work","activeTopic":"s-work"}"""))
        assertEquals("s-work", repo.activate("work"))
        val put = server.takeRequest(); assertEquals("PUT", put.method); assertEquals("/api/profiles/active", put.url.encodedPath); assertEquals("""{"id":"work"}""", put.body!!.utf8())
        assertEquals("work", repo.state.value.active)
    }

    @Test fun `choosing Claude Code sends the engine with an opus model`() = runBlocking {
        server.enqueue(json("""{"profile":{"id":"work","name":"Work","engine":"claude-code","model":{"provider":"claude-code","modelId":"opus"}}}"""))
        server.enqueue(json("""{"models":[]}"""))   // 1.15: the engine's model list is read again after the switch
        assertTrue(repo.setEngine("work", ProfileEngines.CLAUDE))
        val r = server.takeRequest(); assertEquals("PATCH", r.method)
        assertEquals("""{"engine":"claude-code","model":{"provider":"claude-code","modelId":"opus"}}""", r.body!!.utf8())
        assertEquals(listOf("opus", "sonnet", "haiku", "fable"), ProfileEngines.CLAUDE_MODELS.map { it.id })
    }

    @Test fun `an unavailable engine surfaces the server's reason`() = runBlocking {
        server.enqueue(json("""{"error":"engine_unavailable","message":"Claude Code is not set up"}""", 409))
        assertFalse(repo.setEngine("work", ProfileEngines.CLAUDE))
        assertEquals("Claude Code is not set up", repo.state.value.error)
    }

    @Test fun `going back to Hearth clears the model`() = runBlocking {
        server.enqueue(json("""{"profile":{"id":"work","name":"Work","engine":"durable"}}"""))
        server.enqueue(json("""{"models":[]}"""))
        assertTrue(repo.setEngine("work", ProfileEngines.HEARTH))
        assertEquals("""{"engine":"durable","model":null}""", server.takeRequest().body!!.utf8())
    }
}
