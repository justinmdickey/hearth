package dev.dickey.hearth.projects

import dev.dickey.hearth.data.ChatParts
import dev.dickey.hearth.feature.chat.HandoffLogic
import dev.dickey.hearth.model.ChatSession
import dev.dickey.hearth.model.ChatSessions
import dev.dickey.hearth.model.Handoff
import dev.dickey.hearth.model.HandoffItem
import dev.dickey.hearth.model.HandoffSide
import dev.dickey.hearth.model.ModelInfo
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** Projects, part 5 without a screen: what a handoff says, which models the picker lists, and the earlier parts of a chat. */
class HandoffTest {
    private val utc = ZoneId.of("UTC")
    private val at = 1_798_003_600_000L
    private fun handoff(id: String = "h1", pending: Boolean = true, resumed: Boolean = false, from: String = "c1", to: String? = "c1-s2") = Handoff(
        id, at, pending, HandoffSide("durable", "llm-collective", "local-a", "Local A", from), HandoffSide("claude-code", "claude-code", "opus", "Claude Opus", to), resumed,
        listOf(HandoffItem("summary", "A summary of the chat so far"), HandoffItem("files", "The project files as they are now")),
        listOf(HandoffItem("earlier_messages", "Not the 41 earlier messages word for word")),
    )
    private fun m(id: String, provider: String, usable: Boolean? = true, code: String? = null, reason: String? = null) = ModelInfo(id, id, provider, 100_000, usable = usable, reasonCode = code, reason = reason)

    @Test fun `a waiting handoff says what the new model gets, and when it is sent`() {
        val u = HandoffLogic.ui(handoff(), sent = false, zone = utc)
        val time = dev.dickey.hearth.feature.projects.ProjectLogic.clock(at, utc)
        assertEquals("Switched from Local A to Claude Opus · $time", u.line)
        assertEquals("Handoff to Claude Opus", u.caption)
        assertEquals("Claude Opus starts from a summary, not from Local A\u2019s memory.", u.first)
        assertEquals(listOf("A summary of the chat so far", "The project files as they are now"), u.carried)
        assertEquals("Sent with your next message.", u.foot)
        assertEquals("Handoff to Claude Opus. It gets: A summary of the chat so far, The project files as they are now. It does not get: the 41 earlier messages word for word. Sent with your next message.", u.spoken)
        assertTrue(time.endsWith("M"))
    }

    @Test fun `once the next message went the card folds, and never says it is still waiting`() {
        val byServer = HandoffLogic.ui(handoff(pending = false), sent = false, zone = utc)
        val byPhone = HandoffLogic.ui(handoff(), sent = true, zone = utc)
        assertNull(byServer.foot); assertNull(byPhone.foot)
        assertTrue(byPhone.folded.startsWith("Handed off to Claude Opus · "))
        assertTrue(byPhone.spoken.endsWith("Sent."))
    }

    @Test fun `switching back says the model kept its own memory`() {
        val u = HandoffLogic.ui(handoff(resumed = true), sent = false, zone = utc)
        assertTrue(u.line.startsWith("Switched back from Local A to Claude Opus"))
        assertEquals("Back to Claude Opus", u.caption)
        assertEquals("Claude Opus still has its own memory of this chat. It also gets what happened while it was away:", u.first)
    }

    @Test fun `a handoff without model names still reads as a sentence`() {
        val h = handoff().let { it.copy(from = it.from.copy(name = null), to = it.to.copy(name = " ")) }
        assertEquals("the new model starts from a summary, not from the other model\u2019s memory.", HandoffLogic.ui(h, false, utc).first)
    }

    @Test fun `the card shown is the one that led into the session the chat runs in`() {
        val first = handoff("h1", to = "c1-s2"); val back = handoff("h2", from = "c1-s2", to = "c1", resumed = true)
        val s = ChatSessions(emptyList(), listOf(first, back))
        assertEquals("h2", HandoffLogic.current(s, "c1")?.id)
        assertEquals("h1", HandoffLogic.current(s, "c1-s2")?.id)
        assertNull(HandoffLogic.current(s, "elsewhere"))
        assertNull(HandoffLogic.current(null, "c1"))
        // The server answered the switch before it named the new session.
        assertEquals("h3", HandoffLogic.current(ChatSessions(emptyList(), listOf(handoff("h3", to = null))), "c1-s9")?.id)
    }

    @Test fun `the picker lists Ghost first, then Claude, leaves out what is switched off, and says why a provider cannot answer`() {
        val g = HandoffLogic.groups(listOf(
            m("zed", "zebra"), m("local-a", "llm-collective"), m("opus", "claude-code", usable = false, code = "not_signed_in"),
            m("off-1", "acme", usable = false, code = "off_for_profile"), m("k1", "keyless", usable = false, code = "no_key"),
            m("d1", "down", usable = false, code = "unreachable"), m("o1", "odd", usable = false, code = "unavailable", reason = "Being updated"), m("o2", "odder", usable = false),
        ), mapOf("zebra" to "Zebra", "keyless" to "Keyless", "down" to "Down", "odd" to "Odd", "odder" to "Odder"))
        assertEquals(listOf("llm-collective", "claude-code", "down", "keyless", "odd", "odder", "zebra"), g.map { it.provider })
        assertEquals("LLM Collective · on your server", g[0].title); assertNull(g[0].blocked)
        assertEquals("Claude", g[1].title); assertEquals("Not signed in on this server", g[1].blocked); assertTrue(g[1].models.isEmpty())
        assertEquals("Not answering right now", g[2].blocked); assertEquals("No key saved", g[3].blocked)
        assertEquals("Being updated", g[4].blocked); assertEquals("Can\u2019t be used right now", g[5].blocked)
    }

    @Test fun `a list from a server that does not say what is usable lists everything`() {
        val g = HandoffLogic.groups(listOf(m("a", "llm-collective", usable = null), m("b", "llm-collective", usable = null)), emptyMap())
        assertEquals(2, g.single().models.size)
    }

    @Test fun `a refused switch says what to do, in the server's words when it has them`() {
        assertEquals("You can switch when this run ends.", HandoffLogic.refused("busy", "A run is working.", false))
        assertEquals("Claude is switched off for Work.", HandoffLogic.refused("model_not_allowed", "Claude is switched off for Work.", false))
        assertEquals("Couldn\u2019t switch: no connection. The chat is as it was.", HandoffLogic.refused(null, "timeout", true))
        assertEquals("Couldn\u2019t switch the model. The chat is as it was.", HandoffLogic.refused("weird", " ", false))
    }

    // ---- the earlier parts

    private fun entry(t: String) = JsonObject(mapOf("id" to JsonPrimitive(t)))
    private val two = ChatSessions(
        listOf(ChatSession("c1", "durable", 1, 2, false), ChatSession("c1-s2", "claude-code", 2, 3, false), ChatSession("c1", "durable", 3, null, true)),
        listOf(handoff("h1"), handoff("h2", from = "c1-s2", to = "c1", resumed = true).let { it.copy(from = it.to.copy(sessionId = "c1-s2"), to = it.from.copy(sessionId = "c1")) }),
    )

    @Test fun `the parts a chat left are read once each and named after their model`() = runBlocking {
        val read = ArrayList<String>()
        val parts = ChatParts({ two }, { read += it; listOf(entry(it)) }, null)
        val page = parts.earlier("c1", active = "c1")!!
        assertEquals(listOf("c1-s2"), read)
        assertEquals("Earlier · with Claude Opus", page.topics.single().title)
        assertEquals(1, page.topics.single().entries.size)
        val other = parts.earlier("c1", active = "c1-s2")!!
        assertEquals("Earlier · with Local A", other.topics.single().title)
    }

    @Test fun `a chat that never changed engine has nothing above it`() = runBlocking {
        val parts = ChatParts({ ChatSessions(listOf(ChatSession("c1", "durable", 1, null, true)), emptyList()) }, { error("not read") }, null)
        assertNull(parts.earlier("c1", "c1"))
    }

    @Test fun `a part that cannot be read says so instead of vanishing`() = runBlocking {
        val parts = ChatParts({ two }, { throw java.io.IOException("offline") }, null)
        assertEquals("Earlier · with Claude Opus · couldn\u2019t be loaded", parts.earlier("c1", "c1")!!.topics.single().title)
    }

    @Test fun `when the server cannot list the parts, what was known stays`() = runBlocking {
        var fail = false
        val parts = ChatParts({ if (fail) throw java.io.IOException("offline") else two }, { listOf(entry(it)) }, null)
        assertEquals(2, parts.load("c1")!!.handoffs.size)
        fail = true
        assertNull(parts.load("c1"))
        assertEquals(2, parts.state.value["c1"]!!.handoffs.size)
        assertEquals(1, parts.earlier("c1", "c1")!!.topics.size)
    }

    @Test fun `a switch answered before the list was read is not lost by the list`() = runBlocking {
        val parts = ChatParts({ ChatSessions(two.sessions, listOf(two.handoffs[0])) }, { emptyList() }, null)
        parts.switched("c1", handoff("h9", to = "c1-s3"))
        parts.switched("c1", handoff("h9", to = "c1-s3"))
        assertEquals(listOf("h9"), parts.state.value["c1"]!!.handoffs.map { it.id })
        assertEquals(listOf("h1", "h9"), parts.load("c1")!!.handoffs.map { it.id })
    }
}
