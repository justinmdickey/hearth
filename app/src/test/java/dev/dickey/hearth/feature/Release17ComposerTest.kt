package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.ContextUsage
import dev.dickey.hearth.feature.chat.LineKind
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 1.7: the context ring's numbers and colours, and the compaction status. */
class Release17ComposerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var sessions: SessionsRepository
    private lateinit var cache: TranscriptCache

    @Before fun setUp() {
        host.start(); host.session("s1", "Bins")
        host.entries["s1"] = host.fixture("entries-search.json").toMutableList()
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        sessions = SessionsRepository(client, settings, scope)
        cache = TranscriptCache(tmp.newFolder("tc"))
        host.acceptNext(3); client.connect(ServerConfig(host.address, host.token))
    }
    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    @Test fun `the ring steps calm amber red at 70 and 90 percent, and is grey with no number`() {
        fun lvl(p: Double?) = ChatLogic.ringLevel(ContextUsage(null, null, p))
        assertEquals(ChatLogic.Ring.Calm, lvl(0.0)); assertEquals(ChatLogic.Ring.Calm, lvl(69.9))
        assertEquals(ChatLogic.Ring.Amber, lvl(70.0)); assertEquals(ChatLogic.Ring.Amber, lvl(90.0))
        assertEquals(ChatLogic.Ring.Red, lvl(90.1)); assertEquals(ChatLogic.Ring.None, lvl(null)); assertEquals(ChatLogic.Ring.None, ChatLogic.ringLevel(null))
    }

    @Test fun `the sheet line says tokens, then percent, then not known`() {
        assertEquals("12,400 of 200,000 tokens used", ChatLogic.usageLine(ContextUsage(12400, 200000, 6.2)))
        assertEquals("13% of the context used", ChatLogic.usageLine(ContextUsage(null, null, 12.5)))
        assertEquals("Context use isn't known yet", ChatLogic.usageLine(ContextUsage(null, null, null)))
    }

    @Test fun `while compacting the line says Compacting with seconds and a Stop action`() {
        val l = ChatLogic.composerLine(null, true, 7, null, compacting = true)!!
        assertEquals(LineKind.Run, l.kind); assertEquals("Compacting · 7 s", l.text); assertEquals("Stop", l.action)
        assertEquals("Working · 7 s", ChatLogic.composerLine(null, true, 7, null)!!.text)
        assertEquals("Offline", ChatLogic.composerLine("Offline", true, 7, null, compacting = true)!!.text)
    }

    @Test fun `attach reads the context numbers, percent as 0 to 100`() = runBlocking {
        val c = ChatController("s1", client, sessions, cache, scope); c.start()
        eventually(what = "usage") { c.state.value.usage != null }
        val u = c.state.value.usage!!
        assertEquals(42000L, u.tokens); assertEquals(200000L, u.maxTokens); assertEquals(21.0, u.percent!!, 0.001)
        c.stop()
    }

    @Test fun `unknown numbers stay unknown`() = runBlocking {
        host.contextUsage = buildJsonObject { put("tokens", JsonNull); put("maxTokens", JsonNull); put("percent", JsonNull) }
        val c = ChatController("s1", client, sessions, cache, scope); c.start()
        eventually(what = "usage") { c.state.value.usage != null }
        assertNull(c.state.value.usage!!.percent); assertTrue(!c.state.value.usage!!.known)
        c.stop()
    }

    @Test fun `compaction start and end drive the status, the ring refreshes, an error shows one notice`() = runBlocking {
        val c = ChatController("s1", client, sessions, cache, scope); c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.pushEvent("s1", buildJsonObject { put("type", "compaction_start"); put("reason", "manual") })
        eventually(what = "compacting") { c.state.value.compactingSince != null }
        host.contextUsage = buildJsonObject { put("tokens", 9000); put("maxTokens", 200000); put("percent", 4.5) }
        host.pushEvent("s1", buildJsonObject { put("type", "compaction_end"); put("aborted", false) })
        eventually(what = "done") { c.state.value.compactingSince == null && c.state.value.usage?.tokens == 9000L }
        assertNull(c.state.value.error)
        host.pushEvent("s1", buildJsonObject { put("type", "compaction_start") })
        eventually(what = "again") { c.state.value.compactingSince != null }
        host.pushEvent("s1", buildJsonObject { put("type", "compaction_end"); put("errorMessage", "Summary failed") })
        eventually(what = "error") { c.state.value.compactingSince == null && c.state.value.error == "Summary failed" }
        assertNotNull(c.state.value.error)
        c.stop()
    }

    /** The shape the live server sent: contextWindow beside maxTokens, and all six kinds in order (zeros included). */
    @Test fun `the context breakdown and the compaction time are read`() = runBlocking {
        host.contextUsage = Json.parseToJsonElement("""{"tokens":6934,"maxTokens":262144,"contextWindow":262144,"percent":2.64,"breakdown":[{"kind":"system","tokens":4915},{"kind":"tools","tokens":1873},{"kind":"summary","tokens":0},{"kind":"messages","tokens":146},{"kind":"toolResults","tokens":0},{"kind":"images","tokens":0}]}""") as JsonObject
        val c = ChatController("s1", client, sessions, cache, scope); c.start()
        eventually(what = "usage") { c.state.value.usage?.breakdown?.size == 6 }
        val u = c.state.value.usage!!
        assertEquals(listOf("system", "tools", "summary", "messages", "toolResults", "images"), u.breakdown.map { it.first })
        assertEquals(6934L, u.breakdown.sumOf { it.second })
        assertEquals("6.9K of 262K tokens", dev.dickey.hearth.feature.chat.ChatLogic.tokensLine(u))
        assertNull(u.compactedAt)
        host.pushEvent("s1", buildJsonObject { put("type", "compaction_end") })
        eventually(what = "compacted") { c.state.value.usage?.compactedAt != null }
        c.stop()
    }
}
