package dev.dickey.hearth.projects

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.ProfilesRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.feature.profiles.ProviderAddLogic
import dev.dickey.hearth.feature.profiles.ProviderAddLogic.Outcome
import dev.dickey.hearth.net.ProfilesApi
import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

/** Adding a provider: a refused key and an address nothing answers at are said plainly, and nothing half-added stays behind. Invented data only. */
class ProviderAddTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @get:Rule val tmp = TemporaryFolder()
    private val asked = CopyOnWriteArrayList<String>()
    /** What the server says of the provider it just made, and whether it lets it be removed. */
    @Volatile private var made = provider("ok", null)
    @Volatile private var deleteCode = 200
    @Volatile private var createCode = 201
    private val listed = CopyOnWriteArrayList<String>()

    private fun provider(status: String, error: String?) =
        """{"id":"corner-box","name":"Corner box","kind":"openai","baseUrl":"https://example.com/v1","builtin":false,"configured":true,"enabled":true,"modelCount":${if (status == "ok") 2 else 0},"status":"$status","error":${error?.let { "\"$it\"" } ?: "null"},"keyHint":null}"""
    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private val repo by lazy {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath; asked += request.method + " " + p
                return when {
                    request.method == "POST" && p == "/api/providers" -> if (createCode == 201) { listed += made; json(made, 201) } else json("""{"error":"conflict","message":"too many providers"}""", createCode)
                    request.method == "DELETE" && p == "/api/providers/corner-box" -> { if (deleteCode == 200) listed.clear(); json("{}", deleteCode) }
                    p == "/api/providers" -> json("""{"providers":[${listed.joinToString(",")}]}""")
                    p == "/api/models" -> json("""{"models":[]}""")
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        server.start()
        val cfg = ServerConfig(server.url("/").toString(), "tok")
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        ProfilesRepository(ProfilesApi(OkHttpClient()) { cfg }, settings, scope)
    }
    @After fun stop() { server.close(); scope.cancel() }

    @Test fun `the page needs a name and an http address before it asks`() {
        assertFalse(ProviderAddLogic.ready("", "https://example.com/v1")); assertFalse(ProviderAddLogic.ready("Corner box", "example.com"))
        assertTrue(ProviderAddLogic.ready("Corner box", "https://example.com/v1"))
        assertEquals("Asking Corner box for its list of models. This can take 15 seconds.", ProviderAddLogic.checking(" Corner box "))
    }

    @Test(timeout = 20000) fun `a provider that answers is added and stays`() = runBlocking {
        val r = repo.addProviderChecked(" Corner box ", "https://example.com/v1", "k-invented")
        assertEquals(Outcome.Added, r.how); assertEquals(null, r.line)
        assertFalse("nothing is removed", asked.any { it.startsWith("DELETE") })
        assertEquals(listOf("corner-box"), repo.state.value.providers.map { it.id })
    }

    @Test(timeout = 20000) fun `a refused key says so, and nothing is added`() = runBlocking {
        made = provider("error", "could not fetch the Corner box model list: Corner box answered HTTP 401")
        val r = repo.addProviderChecked("Corner box", "https://example.com/v1", "k-invented")
        assertEquals(Outcome.KeyRejected, r.how)
        assertEquals("Corner box didn\u2019t accept this key. Check it and paste it again. Nothing was added.", r.line)
        assertTrue(asked.contains("DELETE /api/providers/corner-box")); assertFalse(r.kept)
        assertTrue("the list has no half-added provider", repo.state.value.providers.isEmpty())
        // 403 is the key too; without a key the words do not blame one that was never typed.
        made = provider("error", "could not fetch the Corner box model list: Corner box answered HTTP 403")
        assertEquals("Corner box needs a key. Paste one and try again. Nothing was added.", repo.addProviderChecked("Corner box", "https://example.com/v1", "").line)
    }

    @Test(timeout = 20000) fun `an address nothing answers at says so, and nothing is added`() = runBlocking {
        made = provider("error", "could not fetch the Corner box model list: fetch failed")
        val r = repo.addProviderChecked("Corner box", "https://example.com/v1", "k-invented")
        assertEquals(Outcome.Unreachable, r.how)
        assertEquals("Nothing answered at that address. Check it, or try again when the service is up. Nothing was added.", r.line)
        assertTrue(repo.state.value.providers.isEmpty())
        // A wrong path answers, but not with a list of models: the address is what to check.
        made = provider("error", "could not fetch the Corner box model list: Corner box answered HTTP 404")
        assertEquals(Outcome.Unreachable, repo.addProviderChecked("Corner box", "https://example.com/v1", "k-invented").how)
    }

    @Test(timeout = 20000) fun `when it cannot be taken off again the page says it is in the list`() = runBlocking {
        made = provider("error", "could not fetch the Corner box model list: Corner box answered HTTP 401"); deleteCode = 500
        val r = repo.addProviderChecked("Corner box", "https://example.com/v1", "k-invented")
        assertTrue(r.kept)
        assertEquals("Corner box didn\u2019t accept this key. Check it and paste it again. It is in the list without a working key: open it there to change the key.", r.line)
        assertEquals(listOf("corner-box"), repo.state.value.providers.map { it.id })
    }

    @Test(timeout = 20000) fun `a refusal by the server is shown in its own words`() = runBlocking {
        createCode = 409
        val r = repo.addProviderChecked("Corner box", "https://example.com/v1", "k-invented")
        assertEquals(Outcome.Failed, r.how); assertEquals("too many providers", r.line)
    }

    @Test fun `a status this app does not know is not called a refused key`() {
        assertEquals(Outcome.Added, ProviderAddLogic.outcome(dev.dickey.hearth.model.ProviderInfo("x", "X", true, true, 0, "no_key", null, null)))
    }
}
