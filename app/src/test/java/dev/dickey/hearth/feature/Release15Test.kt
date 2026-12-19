package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.activity.ActivityLogic
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.notify.Alerts
import dev.dickey.hearth.notify.NotifyLogic
import dev.dickey.hearth.notify.RunWatcher
import dev.dickey.hearth.ui.theme.TabRoutes
import dev.dickey.hearth.ui.theme.tabSlideDir
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections

private class Recorder : Alerts {
    val done = Collections.synchronizedList(mutableListOf<String>())
    val automations = Collections.synchronizedList(mutableListOf<String>())
    val approvals = Collections.synchronizedList(mutableListOf<String>())
    val cleared = Collections.synchronizedList(mutableListOf<String>())
    override fun done(sessionId: String, title: String, text: String) { done += "$sessionId|$text" }
    override fun automation(sessionId: String, name: String, text: String) { automations += "$name|$text" }
    override fun approval(sessionId: String, approvalId: String, summary: String) { approvals += "$approvalId|$summary" }
    override fun clearApproval(approvalId: String) { cleared += approvalId }
}

/** 1.5: the bottom tabs, the Activity run and notifications from the background connection (against the fake server). */
class Release15Test {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val alerts = Recorder()
    private val visible = MutableStateFlow(false)
    private lateinit var client: PiHostClient
    private lateinit var settings: SettingsStore
    private lateinit var sessions: SessionsRepository

    @Before fun setUp() {
        host.start()
        host.session("s1", "Bins")
        host.entries["s1"] = host.fixture("entries-search.json").toMutableList()
        settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        sessions = SessionsRepository(client, settings, scope)
        RunWatcher(null, client, sessions, settings, TranscriptCache(tmp.newFolder("tc")), alerts, visible, scope).start()
        host.acceptNext(3)
        client.connect(ServerConfig(host.address, host.token))
        runBlocking { eventually(what = "connected") { host.connections.get() > 0 } }
    }

    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun status(id: String, st: String) = host.push(buildJsonObject { put("v", 1); put("type", "sessions.status"); put("sessionId", id); put("status", st); put("running", true) })

    @Test fun `a waiting approval notifies with a plain summary, and clears when it is gone`() = runBlocking {
        host.requestApproval("s1", "a1", "Hearth wants to: run a command with elevated privileges", "sudo true")
        eventually(what = "approval alert") { alerts.approvals.isNotEmpty() }
        assertEquals("a1|run a command with elevated privileges", alerts.approvals.single())
        host.dropApproval("s1", "a1")
        eventually(what = "cleared") { alerts.cleared.contains("a1") }
    }

    @Test fun `an approval is not announced twice, nor when the person is looking at that chat`() = runBlocking {
        host.requestApproval("s1", "a1", "Hearth wants to: x", "")
        eventually { alerts.approvals.size == 1 }
        host.requestApproval("s1", "a2", "Hearth wants to: y", "")
        eventually { alerts.approvals.size == 2 }
        assertEquals(listOf("a1|x", "a2|y"), alerts.approvals.toList())
        visible.value = true; sessions.open.value = "s1"
        host.requestApproval("s1", "a3", "Hearth wants to: z", "")
        delay(300)
        assertEquals(2, alerts.approvals.size)
    }

    @Test fun `the approval switch turns the alert off`() = runBlocking {
        settings.setNotifyApproval(false)
        host.requestApproval("s1", "a1", "Hearth wants to: x", "")
        delay(300)
        assertTrue(alerts.approvals.isEmpty())
    }

    @Test fun `a run that finishes in the background says so`() = runBlocking {
        status("s1", "streaming"); delay(100); status("s1", "idle")
        eventually(what = "done alert") { alerts.done.isNotEmpty() }
        assertTrue(alerts.done.single().startsWith("s1|"))
        assertTrue(alerts.automations.isEmpty())
    }

    @Test fun `a finished automation uses its own alert and its own switch`() = runBlocking {
        host.entries["s1"] = host.fixture("entries-search.json").toMutableList().also { l ->
            l[0] = parseObject(l[0].toString().replace("\"role\":\"user\"", "\"role\":\"user\",\"automation\":\"Morning check-in\""))!!
        }
        status("s1", "streaming"); delay(100); status("s1", "idle")
        eventually(what = "automation alert") { alerts.automations.isNotEmpty() }
        assertTrue(alerts.automations.single().startsWith("Morning check-in|"))
        assertTrue(alerts.done.isEmpty())
    }

    @Test fun `tab slides follow tab order, pushes are not tab slides`() {
        assertEquals(listOf("chat", "brain", "activity", "settings"), TabRoutes)
        assertEquals(1, tabSlideDir("chat", "brain")); assertEquals(-1, tabSlideDir("settings", "activity")); assertEquals(1, tabSlideDir("brain", "settings"))
        assertNull(tabSlideDir("brain", "memory")); assertNull(tabSlideDir("brain", "brain")); assertNull(tabSlideDir(null, "chat"))
    }

    @Test fun `the activity tab shows the steps since the last message`() {
        fun step(k: String, st: StepStatus, a: Long, b: Long?) = StepItem(k, StepKind.Tool, "web_search", status = st, startedAt = a, endedAt = b)
        val t = Transcript(items = listOf(UserItem("u1", "old"), step("old", StepStatus.Done, 0, 1000), UserItem("u2", "new"), step("a", StepStatus.Done, 10_000, 20_000), AssistantItem("x", "hi"), step("b", StepStatus.Running, 30_000, null)), running = true)
        val steps = ActivityLogic.lastRun(t)
        assertEquals(listOf("a", "b"), steps.map { it.key })
        assertEquals("1 min · 2 steps", ActivityLogic.summary(steps, 80_000))
        assertEquals("10 s", ActivityLogic.time(steps[0], 80_000)); assertEquals("50 s", ActivityLogic.time(steps[1], 80_000))
        assertTrue(ActivityLogic.lastRun(null).isEmpty())
    }

    @Test fun `approval summary drops the prefix`() {
        assertEquals("run a command", NotifyLogic.approvalSummary("Hearth wants to: run a command"))
        assertEquals("do something", NotifyLogic.approvalSummary(""))
    }
}
