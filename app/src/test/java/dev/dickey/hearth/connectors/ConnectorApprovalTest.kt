package dev.dickey.hearth.connectors

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.model.ApprovalStatus
import dev.dickey.hearth.model.ConnectorAsk
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

/** "Always allow" on the card: the server is told first, then the question is answered, and nothing by halves. */
class ConnectorApprovalTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var c: ChatController
    private val told = CopyOnWriteArrayList<ConnectorAsk>()
    @Volatile private var tell: suspend (ConnectorAsk) -> Unit = {}

    @Before fun setUp() {
        host.start(); host.session("s1", "Chat"); host.entries["s1"] = mutableListOf()
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        c = ChatController("s1", client, SessionsRepository(client, settings, scope), TranscriptCache(tmp.newFolder("tc")), scope, always = { told += it; tell(it) })
        host.acceptNext(3); client.connect(ServerConfig(host.address, host.token))
        c.start(); runBlocking { eventually { c.state.value.attached } }
    }
    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun ask(can: Boolean = true, risk: String = "connector") = runBlocking {
        host.requestApproval("s1", "apr_1", "Hearth wants to: use Example Mail: send_message (Work profile)", "Connector: Example Mail\nTool: send_message\n\n{}", truncated = false,
            extra = parseObject("""{"tool":"send_message","risk":"$risk","connector":{"id":"Example_Mail","name":"Example Mail","tool":"send_message","canAlwaysAllow":$can}}"""))
        eventually(what = "card") { c.state.value.waiting }
    }
    private val card get() = c.state.value.approvals.single()

    @Test fun `it is told to the server, then answered with Allow`() = runBlocking {
        ask(); assertEquals("Example Mail", card.connector?.name)
        val gate = CompletableDeferred<Unit>(); tell = { gate.await() }
        val a = async(Dispatchers.Default) { c.alwaysAllow("apr_1") }
        eventually(what = "busy") { c.state.value.approvals.single().busy }
        assertFalse("a second tap does nothing", c.alwaysAllow("apr_1")); c.answerApproval("apr_1", false)
        assertNull("nothing is answered before the server took it", host.answers["apr_1"])
        gate.complete(Unit); assertTrue(a.await())
        assertEquals(listOf("send_message"), told.map { it.tool }); assertEquals(true, host.answers["apr_1"]); assertEquals(ApprovalStatus.Allowed, card.status)
    }

    @Test fun `refused by the server - nothing is answered and it says why`() = runBlocking {
        ask(); tell = { throw ProjectsException("This one always asks.", 409, "conflict") }
        assertFalse(c.alwaysAllow("apr_1"))
        assertNull(host.answers["apr_1"]); assertEquals(ApprovalStatus.Pending, card.status); assertFalse(card.busy); assertEquals("This one always asks.", c.state.value.error)
        c.answerApproval("apr_1", true); assertEquals("Allow still works", true, host.answers["apr_1"])
    }

    @Test fun `never sent when the server did not offer it`() = runBlocking {
        ask(can = false); assertFalse(c.alwaysAllow("apr_1")); assertEquals(0, told.size); assertNull(host.answers["apr_1"])
    }

    @Test fun `never sent for a tool that deletes`() = runBlocking {
        ask(risk = "connector_destructive"); assertFalse(c.alwaysAllow("apr_1")); assertEquals(0, told.size)
    }
}
