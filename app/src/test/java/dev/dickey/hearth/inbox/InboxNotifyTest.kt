package dev.dickey.hearth.inbox

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.InboxMark
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.Recorder
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.notify.NotifyLogic
import dev.dickey.hearth.notify.RunWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the Inbox changes about notifications: a failed run says "Failed", a snoozed chat stays quiet, and without the Inbox nothing changes. */
class InboxNotifyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val alerts = Recorder()
    private lateinit var client: PiHostClient
    private lateinit var settings: SettingsStore
    /** What the server says of the chat; null = a server without the Inbox. */
    @Volatile private var mark: InboxMark? = null
    @Volatile private var failed = false

    @Before fun setUp() {
        host.start()
        host.session("s1", "Bins")
        host.entries["s1"] = host.fixture("entries-search.json").toMutableList()
        settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        runBlocking { settings.setCurrentSession("s1") }
        val sessions = SessionsRepository(client, settings, scope)
        RunWatcher(null, client, sessions, settings, TranscriptCache(tmp.newFolder("tc")), alerts, MutableStateFlow(false), scope, inbox = { mark }, failed = { failed }).start()
        host.acceptNext(3)
        client.connect(ServerConfig(host.address, host.token))
        runBlocking { eventually(what = "connected") { host.connections.get() > 0 } }
    }
    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun status(st: String) = host.push(buildJsonObject { put("v", 1); put("type", "sessions.status"); put("sessionId", "s1"); put("status", st); put("running", true) })

    @Test fun `a failed run notifies as Failed`() = runBlocking {
        failed = true; mark = InboxMark(InboxMark.NEEDS, "failed", 1, null)
        status("streaming"); delay(100); status("error")
        eventually(what = "the notification") { alerts.done.size == 1 }
        assertEquals("s1|Failed", alerts.done.single())
        assertEquals("Failed", NotifyLogic.FAILED)
    }

    @Test fun `a run that ends in an error the server does not call failed notifies as before`() = runBlocking {
        failed = false
        status("streaming"); delay(100); status("error")
        eventually(what = "the notification") { alerts.done.size == 1 }
        assertFalse(alerts.done.single().endsWith("|Failed"))
    }

    @Test fun `a run that ended with a question does not say it finished`() = runBlocking {
        mark = InboxMark(InboxMark.NEEDS, "question", 1, null)
        status("streaming"); delay(100); status("idle"); delay(800)
        assertTrue(alerts.done.isEmpty())
    }

    @Test fun `a snoozed chat does not notify when a run in it finishes`() = runBlocking {
        mark = InboxMark(InboxMark.SNOOZED, null, 1, 2)
        status("streaming"); delay(100); status("idle"); delay(800)
        assertTrue(alerts.done.isEmpty())
        // Awake again, it does.
        mark = InboxMark(InboxMark.WORKING, null, 1, null)
        status("streaming"); delay(100); status("idle")
        eventually(what = "the notification") { alerts.done.size == 1 }
    }

    @Test fun `a snoozed chat still says when it failed`() = runBlocking {
        failed = true; mark = InboxMark(InboxMark.SNOOZED, null, 1, 2)
        status("streaming"); delay(100); status("error")
        eventually(what = "the notification") { alerts.done.size == 1 }
        assertEquals("s1|Failed", alerts.done.single())
    }

    @Test fun `without the Inbox a finished run notifies as it always did`() = runBlocking {
        mark = null; failed = false
        status("streaming"); delay(100); status("idle")
        eventually(what = "the notification") { alerts.done.size == 1 }
        assertFalse(alerts.done.single().endsWith("|Failed"))
    }

    @Test fun `a failed automation is an automation notice, held back with the others`() = runBlocking {
        host.entries["s1"] = mutableListOf(
            parseObject("""{"type":"message","id":"u1","message":{"role":"user","timestamp":1,"automation":"Morning weather","content":"Check the weather"}}""")!!,
            parseObject("""{"type":"message","id":"a1","message":{"role":"assistant","timestamp":2,"content":[{"type":"text","text":"Looking"}]}}""")!!,
        )
        failed = true; mark = InboxMark(InboxMark.NEEDS, "failed", 1, null)
        // "Finished" is off, automations are on: this one is an automation.
        settings.setNotifyDone(false)
        status("streaming"); delay(100); status("error")
        eventually(what = "the notification") { alerts.automations.size == 1 }
        assertEquals("Morning weather|Failed", alerts.automations.single())
        settings.setNotifyDone(true); settings.setNotifyAutomation(false)
        status("streaming"); delay(100); status("error"); delay(800)
        assertEquals(1, alerts.automations.size); assertTrue(alerts.done.isEmpty())
    }
}
