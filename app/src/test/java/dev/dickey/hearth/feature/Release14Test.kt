package dev.dickey.hearth.feature

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.HaRepository
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.BrainException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Home Assistant connection and anchored approval cards (Hearth 1.4). */
class Release14Test {
    private val host = FakePiHost()
    private lateinit var api: BrainApi
    private lateinit var repo: HaRepository

    @Before fun setUp() {
        host.start()
        api = BrainApi(OkHttpClient()) { ServerConfig(host.address, host.token) }
        repo = HaRepository(api)
    }
    @After fun tearDown() { host.stop() }

    @Test fun `not connected has no user and no error`() = runBlocking {
        repo.refresh()
        val s = repo.status.value!!
        assertFalse(s.connected); assertNull(s.user); assertNull(s.error); assertEquals("http://ha.test:8123", s.url)
    }

    @Test fun `connect sends address and token and shows the user`() = runBlocking {
        repo.refresh()
        assertNull(repo.connect("http://ha2.test:8123/", "tok123"))
        val s = repo.status.value!!
        assertTrue(s.connected); assertEquals("Sam", s.user); assertNull(s.error); assertEquals("http://ha2.test:8123", s.url)
        assertEquals("tok123", host.brain.haToken)
        // the token is never in what the server returns
        assertFalse(api.ha().toString().contains("tok123"))
    }

    @Test fun `connected without a user name still counts as connected`() = runBlocking {
        host.brain.haToken = "t"; host.brain.haUser = null
        repo.refresh()
        assertTrue(repo.status.value!!.connected); assertNull(repo.status.value!!.user)
    }

    @Test fun `a saved token the server cannot use shows the server's error`() = runBlocking {
        host.brain.haToken = "old"; host.brain.haError = "Home Assistant rejected the saved token."
        repo.refresh()
        val s = repo.status.value!!
        assertFalse(s.connected); assertEquals("Home Assistant rejected the saved token.", s.error)
    }

    @Test fun `a refused token gives the server's message and changes nothing`() = runBlocking {
        host.brain.haToken = "good"
        repo.refresh()
        val msg = repo.connect("", "bad")
        assertEquals("Home Assistant rejected the token. Create a new long-lived access token and try again.", msg)
        assertEquals("good", host.brain.haToken)
        assertTrue(repo.status.value!!.connected)
    }

    @Test fun `unreachable address and url-only without a token are 400s with a message`() = runBlocking {
        assertEquals("Can't reach Home Assistant at http://unreachable:1", repo.connect("http://unreachable:1", "t"))
        assertEquals("There is no token yet. Add one first.", repo.connect("http://ha.local:8123", ""))
        assertEquals("Send a token, an address, or both.", repo.connect("", ""))
        assertNull(host.brain.haToken)
    }

    @Test fun `an empty address is not sent`() = runBlocking {
        repo.connect("  ", "tok")
        assertFalse(host.brain.haPuts.last().containsKey("url"))
    }

    @Test fun `raw api 400 carries status`() = runBlocking {
        try { api.connectHa(null, "has space"); throw AssertionError("expected 400") } catch (e: BrainException) { assertEquals(400, e.status) }
    }

    @Test fun `disconnect removes the token, keeps the address, and is idempotent`() = runBlocking {
        repo.connect("http://ha2.test:8123", "tok")
        assertNull(repo.disconnect())
        val s = repo.status.value!!
        assertFalse(s.connected); assertEquals("http://ha2.test:8123", s.url); assertNull(host.brain.haToken)
        assertNull(repo.disconnect())
    }

    @Test fun `offline load keeps no status and says so`() = runBlocking {
        val bad = HaRepository(BrainApi(OkHttpClient()) { null })
        bad.refresh()
        assertNull(bad.status.value); assertEquals("No server set", bad.loadError.value)
    }

    // ---- anchored approvals ----

    private fun step(n: Int) = StepItem("t:$n", StepKind.Tool, "bash", status = StepStatus.Done)
    private fun card(id: String, after: String?) = ApprovalCard(id, "run it", "rm -r x", after = after)
    private fun keys(rows: List<Row>) = rows.map { it.key }

    @Test fun `a card sits right after the Working row for the step that raised it, not at the bottom`() {
        val t = Transcript(items = listOf(UserItem("u:1", "go"), step(1), AssistantItem("a:1", "ok"), UserItem("u:2", "next"), AssistantItem("a:2", "done")))
        val rows = ChatLogic.rows(t, null, approvals = listOf(card("c1", "t:1")))
        assertEquals(listOf("fresh", "u:1", "working:t:1", "apr:c1", "a:1", "u:2", "a:2"), keys(rows))
    }

    @Test fun `a card with no anchor or a vanished anchor goes last`() {
        val t = Transcript(items = listOf(UserItem("u:1", "go"), AssistantItem("a:1", "ok")))
        assertEquals("apr:c1", keys(ChatLogic.rows(t, null, approvals = listOf(card("c1", null)))).last())
        assertEquals("apr:c2", keys(ChatLogic.rows(t, null, approvals = listOf(card("c2", "gone")))).last())
    }

    @Test fun `a card anchored inside a Working group shows after the group`() {
        val t = Transcript(items = listOf(UserItem("u:1", "go")) + (1..8).map { step(it) })
        val k = keys(ChatLogic.rows(t, null, approvals = listOf(card("c1", "t:2"))))
        assertEquals("apr:c1", k[k.indexOf("working:t:1") + 1])
    }

    @Test fun `two cards on one step keep their order`() {
        val t = Transcript(items = listOf(UserItem("u:1", "go"), step(1)))
        val k = keys(ChatLogic.rows(t, null, approvals = listOf(card("c1", "t:1"), card("c2", "t:1"))))
        assertEquals(listOf("working:t:1", "apr:c1", "apr:c2"), k.takeLast(3))
    }
}
