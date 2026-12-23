package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.RateLimitLogic
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
import java.time.ZoneOffset

/** 1.15 against the fake pi-host: no forced thinking on Claude Code, /effort, /compact with instructions, the limit in the stats. */
class Release115ControllerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var sessions: SessionsRepository

    @Before fun setUp() {
        host.start()
        host.session("s1", "Garden")
        host.entries["s1"] = host.fixture("entries-search.json").toMutableList()
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        sessions = SessionsRepository(client, settings, scope)
        host.acceptNext(3)
        client.connect(ServerConfig(host.address, host.token))
    }

    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun controller(engine: String? = null) = ChatController("s1", client, sessions, TranscriptCache(tmp.newFolder()), scope, engine = { engine })
    private fun commands() = host.requestsOfType("pi.command").mapNotNull { it.obj("command") }.filter { it.str("type") != "get_session_stats" }
    private val claudeModel = buildJsonObject { put("provider", "claude-code"); put("modelId", "opus"); put("name", "Opus") }

    @Test fun `a Claude Code chat is not forced to high thinking`() = runBlocking {
        val c = controller("claude-code"); c.start(); eventually { c.state.value.attached }
        assertTrue(c.send("one")); assertTrue(c.send("two"))
        assertEquals(listOf("prompt", "prompt"), commands().map { it.str("type") })
        c.stop()
    }

    @Test fun `the stats naming the claude-code provider is enough`() = runBlocking {
        host.statsExtra = buildJsonObject { put("model", claudeModel) }
        val c = controller(); c.start(); eventually { c.state.value.attached }
        c.refreshUsage()
        assertEquals("claude-code", c.state.value.model?.provider)
        assertTrue(c.send("one"))
        assertEquals(listOf("prompt"), commands().map { it.str("type") })
        c.stop()
    }

    @Test fun `a Hearth chat still sets high thinking once`() = runBlocking {
        val c = controller("durable"); c.start(); eventually { c.state.value.attached }
        assertTrue(c.send("one")); assertTrue(c.send("two"))
        assertEquals(listOf("set_thinking_level", "prompt", "prompt"), commands().map { it.str("type") })
        assertEquals("high", commands().first().str("level"))
        c.stop()
    }

    @Test fun `effort sets the level, and Hearth's default does not override it`() = runBlocking {
        val c = controller("durable"); c.start(); eventually { c.state.value.attached }
        assertNull(c.setThinking("low"))
        assertEquals("low", c.state.value.thinkingLevel)
        assertTrue(c.send("one"))
        val cmds = commands()
        assertEquals(listOf("set_thinking_level", "prompt"), cmds.map { it.str("type") })
        assertEquals("low", cmds.first().str("level"))
        c.stop()
    }

    @Test fun `compact passes instructions when given`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.compactData = buildJsonObject { put("summary", "Earlier: the gate and the hedge."); put("tokensBefore", 52000) }
        assertNull(c.compact("keep the garden notes"))
        assertNull(c.compact())
        val sent = commands().filter { it.str("type") == "compact" }
        assertEquals("keep the garden notes", sent[0].str("customInstructions"))
        assertFalse(sent[1].containsKey("customInstructions"))
        c.stop()
    }

    @Test fun `a Claude Code compact without a summary is not reported as nothing to compact`() = runBlocking {
        val durable = controller("durable"); durable.start(); eventually { durable.state.value.attached }
        assertEquals("Nothing to compact yet", durable.compact())
        durable.stop()
        val claude = controller("claude-code"); claude.start(); eventually { claude.state.value.attached }
        assertNull(claude.compact())
        claude.stop()
    }

    @Test fun `the stats carry the plan limit and the effort`() = runBlocking {
        host.statsExtra = buildJsonObject {
            put("model", claudeModel); put("thinkingLevel", "medium")
            put("rateLimit", parseObject("""{"status":"allowed_warning","rateLimitType":"seven_day","utilization":0.92,"resetsAt":1795683600,"sevenDay":{"utilization":0.92,"resetsAt":1795683600}}""")!!)
        }
        val c = controller(); c.start(); eventually { c.state.value.attached }
        c.refreshUsage()
        assertEquals("medium", c.state.value.thinkingLevel)
        assertEquals("Weekly limit 92% · resets Thu 9:00", RateLimitLogic.line(c.state.value.rateLimit, ZoneOffset.UTC, beforeReset))
        // The limit eases: the line goes.
        host.statsExtra = buildJsonObject { put("model", claudeModel); put("rateLimit", parseObject("""{"status":"allowed","utilization":0.2}""")!!) }
        c.refreshUsage()
        assertNull(RateLimitLogic.line(c.state.value.rateLimit, ZoneOffset.UTC, beforeReset))
        c.stop()
    }

    private val beforeReset = 1_795_600_000_000L   // a day before the Thu 9:00 reset above
    private val hearthModel = buildJsonObject { put("provider", "llm-collective"); put("modelId", "qwen4-35b-a3b"); put("name", "Qwen4") }

    @Test fun `an unknown chat asks the stats before the first prompt and forces high only for a Hearth model`() = runBlocking {
        host.statsExtra = buildJsonObject { put("model", hearthModel) }
        val c = controller(null); c.start(); eventually { c.state.value.attached }
        assertTrue(c.send("one"))
        val all = host.requestsOfType("pi.command").mapNotNull { it.obj("command")?.str("type") }
        assertEquals(listOf("set_thinking_level", "prompt"), all.filter { it != "get_session_stats" })
        assertTrue("the stats were read before deciding", all.indexOf("get_session_stats") in 0 until all.indexOf("set_thinking_level"))
        c.stop()
    }

    @Test fun `an unknown chat whose stats name Claude Code is not forced`() = runBlocking {
        host.statsExtra = buildJsonObject { put("model", claudeModel) }
        val c = controller(null); c.start(); eventually { c.state.value.attached }
        assertTrue(c.send("one"))
        assertEquals(listOf("prompt"), commands().map { it.str("type") })
        c.stop()
    }

    @Test fun `when the engine is still unknown after the stats nothing is forced`() = runBlocking {
        val c = controller(null); c.start(); eventually { c.state.value.attached }
        assertTrue(c.send("one")); assertTrue(c.send("two"))
        assertEquals(listOf("prompt", "prompt"), commands().map { it.str("type") })
        c.stop()
    }

    @Test fun `stats asked before an effort change don't undo it`() = runBlocking {
        host.statsExtra = buildJsonObject { put("model", claudeModel); put("thinkingLevel", "low") }
        val c = controller("claude-code"); c.start(); eventually { c.state.value.attached }
        fun statsAsked() = host.requestsOfType("pi.command").count { it.obj("command")?.str("type") == "get_session_stats" }
        eventually(what = "the first stats") { c.state.value.thinkingLevel == "low" }
        host.statsDelayMs = 600
        val before = statsAsked()
        val stale = async { c.refreshUsage() }
        eventually(what = "stats asked") { statsAsked() > before }
        assertNull(c.setThinking("max"))
        stale.await()
        assertEquals("max", c.state.value.thinkingLevel)
        // A fresh read after the change is believed again.
        host.statsDelayMs = 0
        c.refreshUsage()
        assertEquals("low", c.state.value.thinkingLevel)
        c.stop()
    }
}
