package dev.dickey.hearth.net

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.feature.server.ServerConnect
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConnectionTestTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = OkHttpClient()
    private lateinit var settings: SettingsStore

    @Before fun setUp() { host.start(); settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("s.preferences_pb").also { it.delete() } }, PlainSecretBox()) }
    @After fun tearDown() { scope.cancel(); host.stop() }

    @Test fun `connect saves only after the check passes`() = runBlocking {
        host.acceptNext()
        val r = ServerConnect.attempt(http, settings, host.address, "test-token", null, 4000)
        assertTrue(r is ConnectResult.Ok)
        assertEquals(host.address, settings.server.first()?.address)
        assertEquals("test-token", settings.server.first()?.token)
    }

    @Test fun `a refused token saves nothing and says so`() = runBlocking {
        host.rejectNext(401)
        val r = ServerConnect.attempt(http, settings, host.address, "wrong", null, 4000)
        assertEquals(ConnectResult.Failed("That token was refused."), r)
        assertNull(settings.server.first())
    }

    @Test fun `no answer saves nothing and says can't reach`() = runBlocking {
        val addr = host.address; host.stop()
        val r = ServerConnect.attempt(http, settings, addr, "t", null, 4000)
        assertEquals(ConnectResult.Failed("Can't reach the server. Check the address."), r)
        assertNull(settings.server.first())
    }

    @Test fun `token is stored sealed`() = runBlocking {
        settings.saveServer(dev.dickey.hearth.model.ServerConfig("https://a.b", "sekrit"))
        val raw = java.io.File(tmp.root, "s.preferences_pb").takeIf { it.exists() }?.readBytes()?.toString(Charsets.ISO_8859_1).orEmpty()
        assertTrue("sealed form is stored, not the bare token", "plain:sekrit" in raw && "\u0000sekrit" !in raw)
        assertEquals("sekrit", settings.server.first()?.token)
    }
}
