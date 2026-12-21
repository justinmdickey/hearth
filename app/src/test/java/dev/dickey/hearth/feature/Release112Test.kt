package dev.dickey.hearth.feature

import android.content.Intent
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.glance.appwidget.testing.unit.runGlanceAppWidgetUnitTest
import androidx.glance.testing.unit.hasContentDescription
import androidx.glance.testing.unit.hasText
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.str
import dev.dickey.hearth.notify.RunWatcher
import dev.dickey.hearth.widget.ActionsContent
import dev.dickey.hearth.widget.LiveContent
import dev.dickey.hearth.widget.WidgetReduce
import dev.dickey.hearth.widget.WidgetSink
import dev.dickey.hearth.widget.WidgetState
import dev.dickey.hearth.widget.WidgetStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

private class Sink : WidgetSink {
    val log = Collections.synchronizedList(mutableListOf<String>())
    override fun hasWidgets() = true
    override fun running(sessionId: String, startedAt: Long, needsInput: Boolean) { log += "run:$sessionId:$needsInput" }
    override fun step(sessionId: String, title: String, kind: String, tool: String) { log += "step:$title:$kind:$tool" }
    override fun idle(sessionId: String, line: String?, at: Long) { log += "idle:$sessionId:${line.orEmpty()}" }
    override fun subagent(sessionId: String, event: JsonObject) { log += "subagent:$sessionId:${event.str("callId")}:${event.str("state")}:${event.str("description")}:${event.str("step").orEmpty()}" }
    override fun profile(name: String?, accent: Long) { log += "profile:$name" }
}

/** 1.12: the widgets. What they say (Glance test helpers), what feeds them (RunWatcher events), and the state rules. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Release112Test {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val open get() = Intent()

    private fun live(st: WidgetState, size: DpSize = DpSize(160.dp, 160.dp), check: androidx.glance.appwidget.testing.unit.GlanceAppWidgetUnitTest.() -> Unit) = runGlanceAppWidgetUnitTest {
        setContext(ctx); setAppWidgetSize(size)
        provideComposable { LiveContent(st, open, timeText = { "12:04 PM" }) { ms -> androidx.glance.text.Text("elapsed") } }
        check()
    }

    @Test fun `a run shows the step, the tool, the chip and the elapsed time at 2x2 and larger`() {
        val st = WidgetState(WidgetState.Phase.Running, "s1", "Searching · lentil stew", "search", "web_search", startedAt = 1000, profile = "Personal")
        live(st) { onNode(hasText("Searching · lentil stew")).assertExists(); onNode(hasText("Working")).assertExists(); onNode(hasText("Personal")).assertExists(); onNode(hasText("elapsed")).assertExists() }
        live(st, DpSize(300.dp, 300.dp)) { onNode(hasText("Searching · lentil stew")).assertExists() }   // the plain step, not the raw tool name (issue #4)
    }

    @Test fun `waiting for approval says so in the chip`() {
        live(WidgetState(WidgetState.Phase.NeedsInput, "s1", startedAt = 1)) { onNode(hasText("Waiting on you")).assertExists(); onNode(hasText("Waiting for your OK")).assertExists() }
    }

    @Test fun `idle shows the first line of the last reply and its time`() {
        live(WidgetState(WidgetState.Phase.Idle, "s1", replyLine = "Start with a lentil stew.", replyAt = 5)) { onNode(hasText("Start with a lentil stew.")).assertExists(); onNode(hasText("12:04 PM")).assertExists() }
        live(WidgetState()) { onNode(hasText("Tap to open")).assertExists() }
    }

    @Test fun `the shortcuts show three buttons, labelled when there is height`() = runGlanceAppWidgetUnitTest {
        setContext(ctx); setAppWidgetSize(DpSize(160.dp, 60.dp))
        provideComposable { ActionsContent(WidgetState(profile = "Work"), Intent(), Intent(), Intent()) }
        onNode(hasContentDescription("New chat")).assertExists(); onNode(hasContentDescription("Live")).assertExists(); onNode(hasContentDescription("Transcribe")).assertExists()
        onNode(hasText("Transcribe")).assertDoesNotExist()                                          // 2x1: icons only
    }

    @Test fun `taller shortcuts add labels and the profile`() = runGlanceAppWidgetUnitTest {
        setContext(ctx); setAppWidgetSize(DpSize(300.dp, 120.dp))
        provideComposable { ActionsContent(WidgetState(profile = "Work"), Intent(), Intent(), Intent()) }
        onNode(hasText("Transcribe")).assertExists(); onNode(hasText("New chat")).assertExists(); onNode(hasText("Work")).assertExists()
    }

    @Test fun `state rules - a new run clears the old step, a step keeps the start, idle keeps the last line`() {
        var s = WidgetReduce.idle(WidgetState(), "s1", "First reply", 10)
        assertEquals(WidgetState.Phase.Idle, s.phase); assertEquals("First reply", s.replyLine)
        s = WidgetReduce.running(s, "s1", 100, false); assertNull(s.step); assertEquals(WidgetState.Phase.Running, s.phase)
        s = WidgetReduce.step(s, "s1", "Reading · example.com", "read", "web_fetch"); assertEquals("Reading · example.com", s.step); assertEquals(100, s.startedAt)
        s = WidgetReduce.running(s, "s1", 100, true); assertEquals(WidgetState.Phase.NeedsInput, s.phase); assertEquals("Reading · example.com", s.step)
        s = WidgetReduce.idle(s, "s1", null, 20); assertEquals("First reply", s.replyLine); assertNull(s.step); assertEquals(20, s.replyAt)       // no text: keep the previous line
    }

    @Test fun `the state survives a restart`() {
        val st = WidgetState(WidgetState.Phase.Idle, "s9", replyLine = "Hello", replyAt = 77, profile = "Work", accent = 0xFF5B9BF5)
        WidgetStore(ctx).write(st); assertEquals(st, WidgetStore(ctx).read())
    }
}

/** RunWatcher feeds the widgets from the events it already has: status changes, tool steps, the end of a run. */
class Release112FeedTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sink = Sink()
    private lateinit var client: PiHostClient

    @Before fun setUp() {
        host.start(); host.session("s1", "Bins"); host.entries["s1"] = host.fixture("entries-search.json").toMutableList()
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        runBlocking { settings.setCurrentSession("s1") }
        val sessions = SessionsRepository(client, settings, scope)
        RunWatcher(null, client, sessions, settings, TranscriptCache(tmp.newFolder("tc")), Recorder(), MutableStateFlow(false), scope, null, { null }, { java.time.LocalTime.NOON }, sink).start()
        host.acceptNext(3); client.connect(ServerConfig(host.address, host.token))
        runBlocking { eventually(what = "connected") { host.connections.get() > 0 } }
    }
    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun status(st: String) = host.push(buildJsonObject { put("v", 1); put("type", "sessions.status"); put("sessionId", "s1"); put("status", st); put("running", true) })

    @Test(timeout = 30000) fun `a run goes in as running, then a tool step, then idle with the reply's first line`() = runBlocking {
        status("streaming"); eventually(what = "running") { sink.log.any { it.startsWith("run:s1:false") } }
        host.push(buildJsonObject { put("v", 1); put("type", "pi.event"); put("sessionId", "s1"); put("event", buildJsonObject { put("type", "tool_execution_start"); put("toolName", "web_search"); put("args", buildJsonObject { put("query", "bin day") }) }) })
        eventually(what = "step") { sink.log.any { it.startsWith("step:Looking up bin day:search:web_search") } }
        status("idle"); eventually(what = "idle") { sink.log.any { it.startsWith("idle:s1:") && it.length > "idle:s1:".length } }
    }

    private fun subagent(state: String, step: String? = null) = host.push(buildJsonObject {
        put("v", 1); put("type", "pi.event"); put("sessionId", "s1")
        put("event", buildJsonObject { put("type", "subagent_status"); put("callId", "c1"); put("description", "Checking the bin day"); put("state", state); if (step != null) put("step", step) })
    })

    @Test(timeout = 30000) fun `a subagent reaches the widget as a subagent entry, and done never idles the parent run`() = runBlocking {
        status("streaming"); eventually(what = "running") { sink.log.any { it.startsWith("run:s1:false") } }
        subagent("queued"); eventually(what = "queued subagent") { sink.log.any { it == "subagent:s1:c1:queued:Checking the bin day:" } }
        subagent("running", "Looking up the schedule"); eventually(what = "running subagent") { sink.log.any { it == "subagent:s1:c1:running:Checking the bin day:Looking up the schedule" } }
        subagent("done"); eventually(what = "done subagent") { sink.log.any { it == "subagent:s1:c1:done:Checking the bin day:" } }
        subagent("failed"); eventually(what = "failed subagent") { sink.log.any { it == "subagent:s1:c1:failed:Checking the bin day:" } }
        delay(300); assertFalse(sink.log.any { it.startsWith("idle:") })
    }

    @Test(timeout = 30000) fun `a test conversation never reaches the widgets`() = runBlocking {
        host.session("e2e-x", "e2e-check")
        host.push(buildJsonObject { put("v", 1); put("type", "sessions.status"); put("sessionId", "e2e-x"); put("status", "streaming"); put("running", true) }); delay(500)
        assertFalse(sink.log.any { it.contains("e2e-x") })
    }
}
