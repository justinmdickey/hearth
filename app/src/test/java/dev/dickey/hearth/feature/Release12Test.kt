package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.AccessRepository
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.model.Access
import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.model.ApprovalStatus
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.BrainException
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Access switches and approvals (Hearth 1.2) against the fake server. */
class Release12Test {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var sessions: SessionsRepository
    private lateinit var api: BrainApi
    private lateinit var cache: TranscriptCache

    @Before fun setUp() {
        host.start()
        host.session("s1", "Chat")
        host.entries["s1"] = mutableListOf()
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        sessions = SessionsRepository(client, settings, scope)
        cache = TranscriptCache(tmp.newFolder("tc"))
        api = BrainApi(OkHttpClient()) { ServerConfig(host.address, host.token) }
        host.acceptNext(3)
        client.connect(ServerConfig(host.address, host.token))
    }

    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun controller() = ChatController("s1", client, sessions, cache, scope) { id, allow -> api.answerApproval(id, allow) }

    // ---- Access ----

    @Test fun `access loads all five switches`() = runBlocking {
        val r = AccessRepository(api); r.refresh()
        val s = r.state.value!!
        assertEquals(mapOf(Access.Web to true, Access.Shell to true, Access.HomeAssistant to false, Access.HomelabRead to false, Access.HomelabAdmin to false), s)
    }

    @Test fun `a toggle is sent and kept`() = runBlocking {
        val r = AccessRepository(api); r.refresh()
        r.set(Access.Shell, false)
        assertEquals(false, host.brain.access["shell"]); assertEquals(true, host.brain.access["web"])
        assertEquals(false, r.state.value!![Access.Shell]); assertNull(r.error.value)
        r.set(Access.HomeAssistant, true)
        assertEquals(true, host.brain.access["home_assistant"])
    }

    @Test fun `a refused toggle reverts and says why`() = runBlocking {
        val r = AccessRepository(api); r.refresh()
        host.brain.failAccess = true
        r.set(Access.Web, false)
        assertEquals(true, r.state.value!![Access.Web])
        assertEquals("The server had a problem", r.error.value)
        r.dismissError(); assertNull(r.error.value)
    }

    @Test fun `unknown access key is a bad request`() = runBlocking {
        try { api.setAccess(mapOf("nope" to true)); throw AssertionError("expected BrainException") } catch (e: BrainException) { assertEquals(400, e.status) }
    }

    @Test fun `access offline shows no state and an error`() = runBlocking {
        val bad = AccessRepository(BrainApi(OkHttpClient()) { null })
        bad.refresh()
        assertNull(bad.state.value); assertNotNull(bad.error.value)
    }

    // ---- Approvals over the socket ----

    @Test fun `an approval request becomes a card and Allow is sent`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.requestApproval("s1", "apr_1", "Hearth wants to: run a command with elevated privileges", "sudo -n true; echo exit=\$?")
        eventually(what = "card") { c.state.value.waiting }
        val card = c.state.value.approvals.single()
        assertEquals("run a command with elevated privileges", card.summary)
        assertEquals("sudo -n true; echo exit=\$?", card.detail)
        c.answerApproval("apr_1", true)
        assertEquals(true, host.answers["apr_1"])
        eventually(what = "settled") { c.state.value.approvals.single().status == ApprovalStatus.Allowed }
        assertFalse(c.state.value.waiting)
        c.stop()
    }

    @Test fun `text the server cut can be denied but never allowed`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.requestApproval("s1", "apr_cut", "Hearth wants to: run a command", "echo ok", truncated = true, detailLength = 12000)
        eventually(what = "card") { c.state.value.waiting }
        val card = c.state.value.approvals.single()
        assertTrue(card.truncated); assertEquals(12000, card.detailLength)
        c.answerApproval("apr_cut", true)
        assertNull("Allow must not reach the server", host.answers["apr_cut"])
        assertEquals(ApprovalStatus.Pending, c.state.value.approvals.single().status)
        c.answerApproval("apr_cut", false)
        assertEquals(false, host.answers["apr_cut"])
        c.stop()
    }

    @Test fun `an older server that cut at 2000 characters without saying so is treated as cut`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.requestApproval("s1", "apr_old", "Hearth wants to: run a command", "x".repeat(2000))
        host.requestApproval("s1", "apr_new", "Hearth wants to: run a command", "x".repeat(2000), truncated = false, detailLength = 2000)
        eventually(what = "cards") { c.state.value.approvals.size == 2 }
        assertTrue(c.state.value.approvals.first { it.id == "apr_old" }.truncated)
        assertFalse(c.state.value.approvals.first { it.id == "apr_new" }.truncated)
        c.stop()
    }

    @Test fun `Deny is sent as not confirmed`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.requestApproval("s1", "apr_2", "Hearth wants to: delete files", "rm -r /x")
        eventually { c.state.value.waiting }
        c.answerApproval("apr_2", false)
        assertEquals(false, host.answers["apr_2"])
        eventually { c.state.value.approvals.single().status == ApprovalStatus.Denied }
        c.stop()
    }

    @Test fun `a card that disappears without our answer is expired`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.requestApproval("s1", "apr_3", "Hearth wants to: restart a service", "systemctl restart x")
        eventually { c.state.value.waiting }
        host.dropApproval("s1", "apr_3", "timeout")
        eventually(what = "expired") { c.state.value.approvals.single().status == ApprovalStatus.Expired }
        assertFalse(c.state.value.waiting)
        c.stop()
    }

    @Test fun `answering a card that is already gone says expired`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.requestApproval("s1", "apr_4", "Hearth wants to: do x", "x")
        eventually { c.state.value.waiting }
        synchronized(host.pendingUi) { host.pendingUi["s1"]!!.clear() } // gone on the server without a push (restart)
        c.answerApproval("apr_4", true)
        assertEquals(ApprovalStatus.Expired, c.state.value.approvals.single().status)
        c.stop()
    }

    @Test fun `pending dialogs at attach render the card`() = runBlocking {
        host.requestApproval("s1", "apr_5", "Hearth wants to: open the garage", "ha_act cover.garage open")
        val c = controller(); c.start()
        eventually(what = "card from pendingUi") { c.state.value.waiting }
        assertEquals("open the garage", c.state.value.approvals.single().summary)
        c.stop()
    }

    @Test fun `other dialogs are not approval cards`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.push(kotlinx.serialization.json.buildJsonObject {
            put("v", kotlinx.serialization.json.JsonPrimitive(1)); put("type", kotlinx.serialization.json.JsonPrimitive("pi.ui_request")); put("sessionId", kotlinx.serialization.json.JsonPrimitive("s1"))
            put("request", kotlinx.serialization.json.buildJsonObject { put("type", kotlinx.serialization.json.JsonPrimitive("extension_ui_request")); put("id", kotlinx.serialization.json.JsonPrimitive("x")); put("method", kotlinx.serialization.json.JsonPrimitive("notify")); put("message", kotlinx.serialization.json.JsonPrimitive("hi")) })
        })
        // Drain the socket deterministically instead of sleeping: agent_start is pushed after the notify frame
        // on the same ordered socket and the controller processes frames in order, so once it shows up in the
        // state, the notify frame has already been handled. No wall-clock window to race.
        host.pushEvent("s1", parseObject("""{"type":"agent_start"}""")!!)
        eventually(what = "notify handled") { c.state.value.transcript.running }
        assertTrue(c.state.value.approvals.isEmpty())
        c.stop()
    }

    // ---- Approvals over REST ----

    @Test fun `REST lists and answers an approval`() = runBlocking {
        host.brain.approvals["apr_9"] = kotlinx.serialization.json.buildJsonObject { put("id", kotlinx.serialization.json.JsonPrimitive("apr_9")); put("summary", kotlinx.serialization.json.JsonPrimitive("do x")) }
        assertEquals(1, api.approvals().size)
        api.answerApproval("apr_9", false)
        assertEquals(listOf("apr_9" to "deny"), host.brain.decisions.toList())
        assertTrue(api.approvals().isEmpty())
        try { api.answerApproval("apr_9", true); throw AssertionError("expected 404") } catch (e: BrainException) { assertEquals(404, e.status) }
    }

    @Test fun `with the socket down Allow goes over REST`() = runBlocking {
        val c = controller(); c.start(); eventually { c.state.value.attached }
        host.requestApproval("s1", "apr_6", "Hearth wants to: do y", "y")
        eventually { c.state.value.waiting }
        host.brain.approvals["apr_6"] = kotlinx.serialization.json.buildJsonObject { put("id", kotlinx.serialization.json.JsonPrimitive("apr_6")) }
        client.disconnect()
        c.answerApproval("apr_6", true)
        assertEquals(listOf("apr_6" to "allow"), host.brain.decisions.toList())
        assertEquals(ApprovalStatus.Allowed, c.state.value.approvals.single().status)
        c.stop()
    }

    // ---- Rows ----

    @Test fun `approval cards come after the transcript`() {
        val rows = ChatLogic.rows(Transcript(), null, approvals = listOf(ApprovalCard("a", "x"), ApprovalCard("b", "y", status = ApprovalStatus.Denied)))
        assertEquals(listOf("apr:a", "apr:b"), rows.filterIsInstance<Row.Approval>().map { it.key })
    }
}
