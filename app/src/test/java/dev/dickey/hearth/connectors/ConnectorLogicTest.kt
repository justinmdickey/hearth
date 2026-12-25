package dev.dickey.hearth.connectors

import dev.dickey.hearth.data.InboxApproval
import dev.dickey.hearth.feature.chat.ApprovalText
import dev.dickey.hearth.feature.inbox.InboxLogic
import dev.dickey.hearth.feature.inbox.Offer
import dev.dickey.hearth.feature.profiles.ConnectorFix
import dev.dickey.hearth.feature.profiles.ConnectorLogic
import dev.dickey.hearth.feature.projects.Tone
import dev.dickey.hearth.model.AccountConnector
import dev.dickey.hearth.model.ConnectorAsk
import dev.dickey.hearth.model.ConnectorList
import dev.dickey.hearth.model.ConnectorParse
import dev.dickey.hearth.model.ConnectorState
import dev.dickey.hearth.model.ConnectorTool
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.InboxParse
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.notify.NotifyLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the connector pages and the connector approvals decide. Invented connectors only. */
class ConnectorLogicTest {
    private fun c(name: String, state: ConnectorState = ConnectorState.Ready, on: Boolean = true) = AccountConnector(name.replace(' ', '_'), name, state, on)

    // ---- the server's words

    @Test fun `the feature is off unless the server says so`() {
        assertFalse(ServerFeatures.of(parseObject("""{"projects":1}""")).connectors)
        assertTrue(ServerFeatures.of(parseObject("""{"projects":1,"connectors":1}""")).connectors)
    }

    @Test fun `a list is read, and what is missing or new is never drawn as ready or as harmless`() {
        val l = ConnectorParse.list(parseObject("""{"available":true,"reason":null,"message":null,"checkedAt":5,"connectors":[
            {"id":"A","name":"Example Mail","state":"ready","on":true,"toolCount":12},{"name":"no id"},{"id":"B","state":"resting"}]}""")!!)
        assertEquals(listOf("Example Mail", "B"), l.connectors.map { it.name })
        assertEquals(ConnectorState.Unknown, l.connectors[1].state); assertFalse(l.connectors[1].on)
        val t = ConnectorParse.connector(parseObject("""{"id":"A","tools":[{"name":"x"},{"name":"wipe","destructive":true,"canAlwaysAllow":true}]}"""))!!.tools!!
        assertTrue(t[0].asks); assertFalse(t[0].canAlways); assertFalse("never for one that deletes", t[1].canAlways)
        assertEquals(l.connectors[0], ConnectorParse.connector(ConnectorParse.write(l.connectors[0])))
    }

    // ---- the list

    @Test fun `every state in a word or two`() {
        fun s(st: ConnectorState, on: Boolean = true) = ConnectorLogic.state(c("X", st, on), on)
        assertEquals("Ready" to Tone.Quiet, s(ConnectorState.Ready))
        assertEquals("Needs a sign-in" to Tone.Act, s(ConnectorState.NeedsSignIn))
        assertEquals("Connecting" to Tone.Quiet, s(ConnectorState.Connecting))
        assertEquals("Not answering" to Tone.Act, s(ConnectorState.NotAnswering))
        assertEquals("Blocked by your organization" to Tone.Quiet, s(ConnectorState.Blocked))
        assertEquals("Off" to Tone.Quiet, s(ConnectorState.NeedsSignIn, on = false)); assertEquals("Blocked by your organization" to Tone.Quiet, s(ConnectorState.Blocked, on = false))
        assertEquals("Not known" to Tone.Quiet, s(ConnectorState.Unknown))
    }

    @Test fun `the server's order is kept, a row stays where it is when it is switched, and a new one goes last`() {
        val first = listOf(c("Beta"), c("Alpha"), c("Off One", ConnectorState.Off, false))
        assertEquals(first, ConnectorLogic.placed(first, emptyList()))
        val now = listOf(c("Aaa"), c("Alpha"), c("Beta", ConnectorState.Off, false))
        assertEquals(listOf("Beta", "Alpha", "Aaa"), ConnectorLogic.placed(now, first.map(ConnectorLogic::key)).map { it.name })
    }

    @Test fun `waiting for a sign-in counts also while it is off`() {
        assertTrue(ConnectorLogic.waits(c("Calendar", ConnectorState.NeedsSignIn)))
        assertTrue(ConnectorLogic.waits(c("Calendar", ConnectorState.Off, false).copy(canSignIn = true)))
        assertFalse(ConnectorLogic.waits(c("Notes", ConnectorState.Off, false))); assertFalse("it is on and says what is wrong itself", ConnectorLogic.waits(c("Chat", ConnectorState.NotAnswering).copy(canSignIn = true)))
        assertEquals("1 needs a sign-in", ConnectorLogic.waiting(1)); assertEquals("16 need a sign-in", ConnectorLogic.waiting(16))
    }

    // ---- the default, and what cannot work (docs/fixtures/connector-default.json: the server's own answers)

    private val shared = parseObject(dev.dickey.hearth.feature.Release115SlashTest.fixture("connector-default.json"))!!
    private fun answer(i: Int) = ((shared.arr("steps")!![i]) as kotlinx.serialization.json.JsonObject).obj("answer")!!

    @Test fun `the server's answers - which follow the default, which were set here, and one that goes back`() {
        assertTrue(ServerFeatures.of(shared.obj("features")).connectorDefault); assertFalse("an older server", ServerFeatures.of(parseObject("""{"connectors":1}""")).connectorDefault)
        val l = ConnectorParse.list(shared.obj("list")!!); fun lines(l: ConnectorList) = l.connectors.map { ConnectorLogic.row(it, it.on, "Work", true) }.map { it.title.removePrefix("Example ") + ": " + it.line }
        assertEquals(listOf("Mail: Ready \u00b7 Set here", "Calendar: Needs a sign-in", "Board: Blocked by your organization", "Notes: Off \u00b7 Set here", "Files: Blocked by your organization \u00b7 Set here"), lines(l))
        assertEquals(listOf("Set here", "Follows the default"), l.connectors.take(2).map(ConnectorLogic::whose)); assertNull("not said, not claimed", ConnectorLogic.whose(c("X")))
        val back = ConnectorParse.connector(answer(0).obj("connector"))!!; assertTrue(back.on); assertEquals(true, back.followsDefault); assertEquals("next_message", answer(0).str("applies"))
        val later = ConnectorParse.list(answer(1)); assertEquals("it changes with the default again, one set here does not", listOf("Mail" to true, "Notes" to false), later.connectors.take(2).map { it.name.removePrefix("Example ") to it.on })
        assertFalse(ConnectorParse.connector(answer(2).obj("connector"))!!.on); assertEquals("now", answer(2).str("applies"))
        for (x in l.connectors) assertEquals(x, ConnectorParse.connector(ConnectorParse.write(x)))
    }

    @Test fun `one that is blocked is never switched on, waits for nothing, and says who can change it`() {
        val l = ConnectorParse.list(shared.obj("list")!!).connectors.associateBy { it.name.removePrefix("Example ") }
        fun can(n: String, on: Boolean = l.getValue(n).on) = ConnectorLogic.row(l.getValue(n), on, "Work", true).canSwitch
        assertTrue("on: it can be switched off", can("Board")); assertFalse("off: on would not help", can("Files")); assertTrue(can("Notes")); assertFalse("offline", ConnectorLogic.row(l.getValue("Notes"), false, "Work", false).canSwitch)
        for (n in listOf("Board", "Files")) { assertEquals(ConnectorLogic.ADMIN, ConnectorLogic.why(l.getValue(n))); assertFalse(ConnectorLogic.waits(l.getValue(n).copy(canSignIn = true))) }
        val cal = l.getValue("Calendar"); assertNull("the button says it", ConnectorLogic.why(cal)); assertEquals("no button: the server's sentence", "Sign in to Example Calendar on claude.ai.", ConnectorLogic.why(cal.copy(canSignIn = false)))
    }

    // ---- one connector

    @Test fun `only what the server says runs alone is under Runs by itself`() {
        val g = ConnectorLogic.groups(listOf(
            ConnectorTool("search", readOnly = true, asks = false), ConnectorTool("odd", readOnly = true, asks = true), ConnectorTool("both", readOnly = true, destructive = true, asks = false),
            ConnectorTool("send"), ConnectorTool("draft", asks = false, always = true), ConnectorTool("claims", asks = false)))
        assertEquals(listOf("search"), g.runs.map { it.name })
        assertEquals("in the server's order, allowed or not", listOf("odd", "both", "send", "draft", "claims"), g.asks.map { it.name })
    }

    @Test fun `tool names in words, and as they are when two would read the same`() {
        assertEquals("send message", ConnectorLogic.words("send_message")); assertEquals("get URL list", ConnectorLogic.words("get_URL-list")); assertEquals("create event", ConnectorLogic.words("createEvent"))
        assertEquals("a\u27e8U+202E\u27e9b", ConnectorLogic.words("a\u202eb")); assertEquals("___", ConnectorLogic.words("___"))
        val two = listOf(ConnectorTool("send_it"), ConnectorTool("send-it"), ConnectorTool("read_it"))
        assertEquals(listOf("send_it", "send-it", "Read it"), two.map { ConnectorLogic.toolLine(it, two) })
    }

    // ---- empty

    @Test fun `an empty page says the server's reason and offers what helps`() {
        assertEquals("Sign in to Claude on the server." to ConnectorFix.Claude, ConnectorLogic.empty(ConnectorList(false, "not_signed_in", "Sign in to Claude on the server.")))
        assertEquals("Off for this one." to ConnectorFix.Claude, ConnectorLogic.empty(ConnectorList(false, "claude_off", "Off for this one.")))
        assertEquals("Claude connectors are off in this profile." to ConnectorFix.TurnOn, ConnectorLogic.empty(ConnectorList(false, "account_connectors_off", "They are off here.")))
        assertEquals("Something new." to ConnectorFix.Retry, ConnectorLogic.empty(ConnectorList(false, "a_new_reason", "Something new.")))
        assertEquals("No connectors. Add them on claude.ai." to ConnectorFix.Retry, ConnectorLogic.empty(ConnectorList(true)))
    }

    @Test fun `Claude is asked again only when the list is old`() {
        assertTrue(ConnectorLogic.old(ConnectorList(true), 1_000_000)); assertTrue(ConnectorLogic.old(ConnectorList(true, checkedAt = 1), 1_000_000))
        assertFalse(ConnectorLogic.old(ConnectorList(true, checkedAt = 999_000), 1_000_000)); assertFalse(ConnectorLogic.old(ConnectorList(false, "no_claude"), 1_000_000))
        assertFalse(ConnectorLogic.old(ConnectorList(true, checking = true), 1_000_000))
    }

    // ---- sign in

    @Test fun `only plain https links on claude_ai and claude_com are opened`() {
        for (ok in listOf("https://claude.ai/settings/connectors?x=1#a", "https://claude.com/a", "https://CLAUDE.ai/a")) assertTrue(ok, ConnectorLogic.signInUrl(ok)!!.startsWith("https://claude."))
        for (no in listOf(null, "", "http://claude.ai/a", "https://claude.ai.example.com/", "https://example.com/claude.ai", "https://claude.ai@example.com/", "https://sam@claude.ai/", "https://claude.ai:8443/a",
            "https://www.claude.ai/", "https://notclaude.ai/", "javascript:alert(1)", "intent://claude.ai/#Intent;scheme=https;end", "https:\\\\claude.ai\\a", "https://claude.ai\\@example.com/", " https://claude.ai/", "https://claude.ai/\na", "https://cl\u0430ude.ai/", "claude.ai/a"))
            assertNull("$no", ConnectorLogic.signInUrl(no))
    }

    // ---- the question

    private fun card(extra: String, detail: String = "Connector: Example Mail\\nTool: bash\\n\\n{}", tool: String = "send_message") =
        ApprovalText.card(parseObject("""{"id":"a","method":"confirm","title":"Hearth wants to: use Example Mail: $tool (Work profile)","message":"$detail","tool":"$tool","truncated":false$extra}""")!!)!!
    private val mail = ""","risk":"connector","connector":{"id":"Example_Mail","name":"Example Mail","tool":"send_message","canAlwaysAllow":true}"""

    @Test fun `the card says that a connector asks, which one, and which tool`() {
        val k = card(mail)
        assertEquals("Hearth wants to use a connector", ApprovalText.heading(k)); assertEquals("Example Mail: send message", ApprovalText.title(k))
        assertTrue(ApprovalText.mayAlways(k))
        val shell = card(",\"risk\":\"shell\"", "ls", "bash")
        assertEquals("Hearth wants to", ApprovalText.heading(shell)); assertNull(shell.connector); assertFalse(ApprovalText.mayAlways(shell))
    }

    @Test fun `Always allow is only there when the server says it may be, and never for cut text or one that deletes`() {
        assertFalse(ApprovalText.mayAlways(card(mail.replace("true", "false"))))
        assertFalse(ApprovalText.mayAlways(card(mail.replace("\"connector\",", "\"connector_destructive\","))))
        assertFalse(ApprovalText.mayAlways(card(mail).copy(truncated = true)))
        assertFalse("no tool said", ApprovalText.mayAlways(card(mail.replace("\"tool\":\"send_message\",", ""))))
        assertFalse(ApprovalText.mayAlways(card(",\"risk\":\"connector\"")))
    }

    @Test fun `a connector's tool called bash is not the shell, on the card, in the Inbox or in a notification`() {
        val b = card(mail.replace("send_message", "bash"), detail = "ls", tool = "bash")
        assertEquals("Example Mail: bash", ApprovalText.title(b)); assertEquals("Hearth wants to use a connector", ApprovalText.heading(b))
        val n = NotifyLogic.approvalNote(b)
        assertFalse("no Allow in a notification", n.canAllow); assertEquals("", n.command); assertEquals("Use a connector: Example Mail: bash", n.summary)
        // Only the risk says so: still not the shell.
        assertFalse(NotifyLogic.approvalNote(card(",\"risk\":\"connector\"", "ls", "bash")).canAllow)
        val i = InboxParse.approval(parseObject("""{"id":"a","tool":"bash","summary":"use Example Mail: bash","detail":"ls","truncated":false,"risk":"connector","connector":{"id":"Example_Mail","name":"Example Mail","tool":"bash"}}""")!!)!!
        assertEquals("Connector · Example Mail · bash", InboxLogic.approvalLine(i))
        assertEquals("Connector · use Example Mail: bash", InboxLogic.approvalLine(i.copy(connector = ConnectorAsk("", "", ""))))
    }

    @Test fun `an Inbox row offers Allow only when its text names the connector and the tool, and nothing is deleted`() {
        fun a(detail: String, risk: String = "connector") = InboxApproval("a", "c", "send", risk, "use it", detail, false, detail.length, 0, 0, ConnectorAsk("m", "Example Mail", "send", destructive = risk == "connector_destructive"))
        assertEquals(Offer.Whole, InboxLogic.offer(a("Connector: Example Mail\nTool: send\n\n{}")))
        assertEquals(Offer.Part, InboxLogic.offer(a("{}")))
        assertEquals(Offer.Part, InboxLogic.offer(a("Connector: Example Mail\nTool: send\n\n{}", "connector_destructive")))
        assertEquals(Offer.Part, InboxLogic.offer(a("Connector: Example Mail\nTool: send\n\n{}").copy(connector = ConnectorAsk("", "", ""))))
    }
}
