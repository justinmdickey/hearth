package dev.dickey.hearth.feature

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.CardRow
import dev.dickey.hearth.feature.chat.ChatItem
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.ChatMeta
import dev.dickey.hearth.feature.chat.ComposerLogic
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.RunClock
import dev.dickey.hearth.feature.chat.RunStatus
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.SavedCopyLogic
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.StepText
import dev.dickey.hearth.feature.chat.StepsLogic
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.chat.WorkState
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.net.parseObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** A long chat must not mislead: saved copies, answers among steps, queued messages, the words for work. Pure logic; invented data. */
class ChatTruthLogicTest {
    private fun step(n: Int, status: StepStatus = StepStatus.Done, name: String = "bash", input: String = "ls") = StepItem("t:$n", StepKind.Tool, name, input = input, status = status)
    private fun text(key: String, len: Int, stop: String? = null) = AssistantItem(key, "x".repeat(len), stop = stop)
    private fun rowsOf(vararg items: ChatItem, running: Boolean = false, stale: Boolean = false) = ChatLogic.rows(Transcript(items = items.toList(), running = running), null, stale = stale)
    private fun messages(rows: List<Row>) = rows.filterIsInstance<Row.Message>().map { it.key }
    private fun ev(json: String) = parseObject(json)!!

    // ---- 1. a saved copy is never shown as finished ----

    private val noon = 1_796_040_000_000L   // 2026-11-30 12:00 UTC
    private fun saved(link: LinkState, slow: Boolean = false, failed: Boolean = false, code: String? = null, items: Boolean = true, at: Long? = noon - 3 * 3_600_000L + 51 * 60_000L) =
        SavedCopyLogic.line(false, false, link, slow, failed, code, items, at, noon, ZoneOffset.UTC)

    @Test fun `a chat that is not attached says it is a saved copy, from when, and what is happening`() {
        assertEquals("Saved copy from 9:51 AM · connecting…", saved(LinkState.Connecting)!!.text)
        assertNull("nothing to tap for while it connects", saved(LinkState.Connecting)!!.action)
        assertEquals("three seconds of connecting is a reconnect", "Saved copy from 9:51 AM · reconnecting…", saved(LinkState.Connecting, slow = true)!!.text)
        assertEquals("Saved copy from 9:51 AM · reconnecting…", saved(LinkState.Reconnecting(2))!!.text)
        assertEquals("connected but not yet loaded", "Saved copy from 9:51 AM · connecting…", saved(LinkState.Connected)!!.text)
        val off = saved(LinkState.Idle, slow = true)!!
        assertEquals("Saved copy from 9:51 AM · offline", off.text); assertEquals("Try again", off.action)
        assertEquals("another day carries its date", "Saved copy from Nov 28, 12:00 PM · reconnecting…", saved(LinkState.Reconnecting(1), at = noon - 48 * 3_600_000L)!!.text)
        assertEquals("Saved copy · reconnecting…", saved(LinkState.Reconnecting(1), at = null)!!.text)
    }

    @Test fun `an ordinary open does not flash the saved copy line, but a real problem shows at once`() {
        fun first(link: LinkState, failed: Boolean = false) = SavedCopyLogic.line(false, false, link, false, failed, null, true, noon, noon, ZoneOffset.UTC, opening = true)
        assertNull(first(LinkState.Connected)); assertNull(first(LinkState.Connecting)); assertNull(first(LinkState.Idle))
        assertTrue(first(LinkState.Reconnecting(1)) != null)
        assertTrue(first(LinkState.Connected, failed = true) != null)
    }

    @Test fun `a failed load says so in plain words, and a deleted chat is not retried`() {
        val failed = saved(LinkState.Connected, failed = true, code = "internal")!!
        assertEquals("Saved copy from 9:51 AM · couldn't load this chat", failed.text); assertEquals("Try again", failed.action)
        val gone = saved(LinkState.Connected, failed = true, code = "not_found")!!
        assertEquals("Saved copy from 9:51 AM · this chat is no longer on the server", gone.text); assertNull(gone.action)
        assertEquals("with nothing saved the line stands alone", "This chat is no longer on the server", saved(LinkState.Connected, failed = true, code = "not_found", items = false)!!.text)
        assertEquals("Reconnecting…", saved(LinkState.Reconnecting(1), items = false)!!.text)
    }

    @Test fun `an attached chat and the empty new chat have no such line`() {
        assertNull(SavedCopyLogic.line(true, false, LinkState.Connected, false, false, null, true, noon, noon, ZoneOffset.UTC))
        assertNull(SavedCopyLogic.line(false, true, LinkState.Idle, true, false, null, false, null, noon, ZoneOffset.UTC))
    }

    @Test fun `a saved copy that ends in work says Work, not Work done`() {
        val copy = rowsOf(UserItem("u:1", "go"), step(1), step(2), stale = true)
        assertEquals(WorkState.Unknown, copy.filterIsInstance<Row.Working>().single().state)
        assertEquals("Work", ChatLogic.workingLabel(WorkState.Unknown))
        assertTrue("and nothing claims the run ended", copy.none { it is Row.Note })
        // The same transcript once the server has said the run is over.
        val live = rowsOf(UserItem("u:1", "go"), step(1), step(2))
        assertEquals(WorkState.Done, live.filterIsInstance<Row.Working>().single().state)
        // Work with its reply after it is finished either way.
        assertEquals(WorkState.Done, rowsOf(UserItem("u:1", "go"), step(1), text("a:1", 20), stale = true).filterIsInstance<Row.Working>().single().state)
    }

    @Test fun `a saved copy keeps unfinished steps unfinished`() {
        val entries = listOf(
            ev("""{"type":"message","id":"e1","message":{"role":"user","timestamp":1764579600000,"content":[{"type":"text","text":"Tidy the shed list"}]}}"""),
            ev("""{"type":"message","id":"e2","message":{"role":"assistant","timestamp":1764579601000,"stopReason":"toolUse","content":[{"type":"toolCall","id":"c1","name":"bash","arguments":{"command":"ls"}}]}}"""),
        )
        assertEquals(StepStatus.Running, TranscriptReducer.fromEntries(entries, settle = false).step("t:c1")!!.status)
        assertEquals("the default still settles (the server said the run is over)", StepStatus.Stopped, TranscriptReducer.fromEntries(entries).step("t:c1")!!.status)
    }

    @Test fun `the header's title, model and profile are kept beside the copy`() {
        val meta = ChatMeta.of("Shed list", "Opus", "home", "Personal", "home")
        assertEquals(mapOf("title" to "Shed list", "model" to "Opus", "profileId" to "home", "profileName" to "Personal", "profileIcon" to "home"), meta)
        assertEquals(Triple("home", "Personal", "home"), ChatMeta.profile(meta))
        assertEquals("unknown parts are left out", mapOf("title" to "Shed list"), ChatMeta.of("Shed list", null, null, "Personal", null))
        assertNull(ChatMeta.profile(emptyMap()))
    }

    // ---- 2. an answer is never hidden among the steps ----

    @Test fun `a long text between steps is an answer and stays outside the card`() {
        val rows = rowsOf(UserItem("u:1", "go"), step(1), text("a:long", 300), step(2), text("a:final", 40))
        assertEquals(listOf("u:1", "a:long", "a:final"), messages(rows))
        assertEquals(2, rows.count { it is Row.Working })
    }

    @Test fun `a short note between steps stays in the card, readable`() {
        val rows = rowsOf(UserItem("u:1", "go"), step(1), text("a:note", 299), step(2), text("a:final", 40))
        assertEquals(listOf("u:1", "a:final"), messages(rows))
        assertEquals(listOf("t:1", "a:note", "t:2"), rows.filterIsInstance<Row.Working>().single().items.map { it.key })
    }

    @Test fun `a text the server says ended the turn stays outside, however short`() {
        val rows = rowsOf(UserItem("u:1", "go"), step(1), text("a:answer", 30, stop = "stop"), step(2), text("a:note", 30, stop = "toolUse"), step(3), text("a:final", 40, stop = "stop"))
        assertEquals(listOf("u:1", "a:answer", "a:final"), messages(rows))
    }

    @Test fun `the last text of a turn always shows, even with work after it`() {
        val rows = rowsOf(UserItem("u:1", "go"), step(1), text("a:only", 30), step(2))
        assertEquals(listOf("u:1", "a:only"), messages(rows))
        // A message sent during the run ends that stretch: the text before it shows too.
        val steered = rowsOf(UserItem("u:1", "go"), step(1), text("a:before", 30), step(2), UserItem("u:2", "also this"), step(3), text("a:final", 30))
        assertEquals(listOf("u:1", "a:before", "u:2", "a:final"), messages(steered))
    }

    @Test fun `older Claude turns that marked every text as the end fold by length only`() {
        // Told by a step with no name (its call was never stored)…
        val nameless = rowsOf(UserItem("u:1", "go"), step(1, name = "tool", input = ""), text("a:note", 30, stop = "stop"), step(2), text("a:long", 400, stop = "stop"), step(3), text("a:final", 40, stop = "stop"))
        assertEquals(listOf("u:1", "a:long", "a:final"), messages(nameless))
        // …or by three such texts with work after them.
        val many = rowsOf(UserItem("u:1", "go"), step(1), text("a:1", 30, stop = "stop"), step(2), text("a:2", 30, stop = "stop"), step(3), text("a:3", 30, stop = "stop"), step(4), text("a:final", 40, stop = "stop"))
        assertEquals(listOf("u:1", "a:final"), messages(many))
    }

    @Test fun `the stop reason is read from the message, for Pi and Claude alike`() {
        var t = TranscriptReducer.applyEntry(Transcript(), ev("""{"type":"message","id":"e1","message":{"role":"assistant","timestamp":5,"stopReason":"stop","content":[{"type":"text","text":"All done."}]}}"""))
        assertEquals("stop", (t.items.single() as AssistantItem).stop)
        t = TranscriptReducer.applyEntry(Transcript(), ev("""{"type":"message","id":"e1","message":{"role":"assistant","timestamp":5,"content":[{"type":"text","text":"All done."}]}}"""))
        assertNull("an older entry has none", (t.items.single() as AssistantItem).stop)
    }

    // ---- 3. a message sent mid-run shows once ----

    @Test fun `a message sent during a run waits in the queue row, once`() {
        var t = Transcript(items = listOf(UserItem("u:1", "go"), step(1)), running = true).withWaiting(1, "also check the gate", emptyList())
        assertEquals("not echoed into the middle of the run", listOf("u:1", "t:1"), t.items.map { it.key })
        assertEquals(listOf("also check the gate"), t.queueTexts())
        // The server lists it: still one row.
        t = TranscriptReducer.applyEvent(t, ev("""{"type":"queue_update","steering":["also check the gate"],"followUp":[]}"""))
        assertEquals(listOf("also check the gate"), t.queueTexts())
        assertEquals(1, ChatLogic.rows(t, null).count { it is Row.Queued })
        // More work happens, then the assistant takes the message: it lands there, where it arrived.
        t = t.withItem(step(2))
        t = TranscriptReducer.applyEvent(t, ev("""{"type":"entry_appended","entry":{"type":"message","id":"e7","message":{"role":"user","timestamp":77,"content":[{"type":"text","text":"also check the gate"}]}}}"""))
        t = TranscriptReducer.applyEvent(t, ev("""{"type":"queue_update","steering":[],"followUp":[]}"""))
        assertEquals(listOf("u:1", "t:1", "t:2", "u:77"), t.items.map { it.key })
        assertTrue(t.queueTexts().isEmpty()); assertTrue(t.waiting.isEmpty())
        assertEquals(1, ChatLogic.rows(t, null).count { r -> r is Row.Message && (r.item as? UserItem)?.text == "also check the gate" })
    }

    @Test fun `two different queued messages are both shown, and one still waiting when the run ends is kept`() {
        var t = Transcript(running = true, queued = listOf("first")).withWaiting(1, "first", emptyList()).withWaiting(2, "second", emptyList())
        assertEquals(listOf("first", "second"), t.queueTexts())
        t = t.copy(queued = emptyList()).settled()
        assertEquals("not lost: echoed until their entries arrive", listOf("first", "second"), t.items.filterIsInstance<UserItem>().map { it.text })
        assertTrue(t.waiting.isEmpty())
    }

    @Test fun `the queue line counts in plain words`() {
        assertEquals("1 message waiting for the next step", ChatLogic.queueLine(1))
        assertEquals("3 messages waiting for the next step", ChatLogic.queueLine(3))
    }

    @Test fun `a message that arrives after its send timed out leaves the field`() {
        val held = ComposerState(text = "also check the gate", notice = "The server didn't answer")
        val after = ComposerLogic.afterLateSend(held, "also check the gate")
        assertEquals("", after.text); assertNull(after.notice); assertEquals(ComposerLogic.SENT_AFTER_ALL, after.quiet)
        assertEquals("edited meanwhile: left alone", held.copy(text = "also check the gate and the hedge"), ComposerLogic.afterLateSend(held.copy(text = "also check the gate and the hedge"), "also check the gate"))
        // More was typed while it was on its way: the message came back above it, and only the message leaves again.
        val both = ComposerLogic.giveBack(ComposerState(text = "and the hedge"), "also check the gate", emptyList())
        assertEquals("also check the gate\n\nand the hedge", both.text)
        assertEquals("and the hedge", ComposerLogic.afterLateSend(both, "also check the gate").text)
        assertEquals("also check the gate", ComposerLogic.giveBack(ComposerState(), "also check the gate", emptyList()).text)
        assertEquals("also check the gate", TranscriptReducer.userText(ev("""{"type":"message","id":"e7","message":{"role":"user","timestamp":77,"content":[{"type":"text","text":"also check the gate"}]}}""")))
        assertNull(TranscriptReducer.userText(ev("""{"type":"message","id":"e8","message":{"role":"assistant","timestamp":78,"content":[{"type":"text","text":"ok"}]}}""")))
    }

    // ---- 4. honest words for work ----

    @Test fun `the card says Working only while the run is live`() {
        val live = rowsOf(UserItem("u:1", "go"), step(1), step(2, StepStatus.Running), running = true)
        assertEquals("Working", ChatLogic.workingLabel(live.filterIsInstance<Row.Working>().single().state))
        // All its steps are done but the run goes on: still Working, not Work done.
        val between = rowsOf(UserItem("u:1", "go"), step(1), step(2), running = true)
        assertEquals("Working", ChatLogic.workingLabel(between.filterIsInstance<Row.Working>().single().state))
        assertEquals("Work done", ChatLogic.workingLabel(rowsOf(UserItem("u:1", "go"), step(1), text("a:1", 10)).filterIsInstance<Row.Working>().single().state))
        // An earlier turn's card is not live because a later run is.
        val two = rowsOf(UserItem("u:1", "go"), step(1), text("a:1", 10), UserItem("u:2", "more"), step(2), running = true).filterIsInstance<Row.Working>()
        assertEquals(listOf(WorkState.Done, WorkState.Live), two.map { it.state })
    }

    @Test fun `only tool calls count as steps, with a correct singular and no timer while live`() {
        val items = listOf<ChatItem>(StepItem("k:1", StepKind.Thought, "thinking", output = "hm", status = StepStatus.Done), step(1).copy(startedAt = 0L, endedAt = 5_000L), text("a:1", 20))
        fun work(items: List<ChatItem>, state: WorkState = WorkState.Done) = Row.Working("w", items, state)
        assertEquals("Ran 1 command\u00a0· 5\u00a0s", StepsLogic.headline(work(items)))
        assertEquals("the one timer is above the field", "Working · step 1", StepsLogic.headline(work(items, WorkState.Live)))
        assertEquals("1 failed", StepsLogic.errors(work(listOf(step(1), step(2, StepStatus.Failed), step(3)))))
        assertEquals("2 failed", StepsLogic.errors(work(listOf(step(1, StepStatus.Failed), step(2, StepStatus.Failed)))))
        assertEquals("Thought", StepsLogic.headline(work(listOf(StepItem("k:1", StepKind.Thought, "thinking", output = "hm", status = StepStatus.Done)))))
    }

    @Test fun `thinking with nothing in it makes no row`() {
        val t = TranscriptReducer.applyEntry(Transcript(), ev("""{"type":"message","id":"e1","message":{"role":"assistant","timestamp":5,"content":[{"type":"thinking","thinking":""},{"type":"text","text":"Hello"}]}}"""))
        assertEquals(listOf("a:5:1"), t.items.map { it.key })
        val kept = TranscriptReducer.applyEntry(Transcript(), ev("""{"type":"message","id":"e1","message":{"role":"assistant","timestamp":5,"content":[{"type":"thinking","thinking":"Weighing it."}]}}"""))
        assertEquals("Thought", StepText.title(kept.items.single() as StepItem))
    }

    @Test fun `steps with no name fold into one quiet line, and one that failed stays its own`() {
        val orphan = TranscriptReducer.applyEntry(Transcript(), ev("""{"type":"message","id":"e1","message":{"role":"toolResult","toolCallId":"c9","toolName":"tool","timestamp":5,"content":[{"type":"text","text":"ok"}]}}""")).items.single() as StepItem
        assertTrue(orphan.nameless)
        assertFalse("a real call is not", step(1).nameless)
        val items = listOf<ChatItem>(step(1), orphan, orphan.copy(key = "t:c10"), orphan.copy(key = "t:c11"), step(2))
        val rows = ChatLogic.cardRows(items)
        assertEquals(listOf(CardRow.One(items[0]), CardRow.Unnamed("t:c9", 3), CardRow.One(items[4])), rows)
        assertEquals("3 earlier steps · details weren't saved", ChatLogic.unnamedLine(3))
        assertEquals("1 earlier step · details weren't saved", ChatLogic.unnamedLine(1))
        val bad = orphan.copy(key = "t:c12", status = StepStatus.Failed)
        assertEquals(listOf(CardRow.Unnamed("t:c9", 1), CardRow.One(bad), CardRow.Unnamed("t:c10", 1)), ChatLogic.cardRows(listOf(orphan, bad, orphan.copy(key = "t:c10"))))
        assertEquals("Worked · failed", StepText.title(bad))
        assertEquals("a long one is all there", 100, ChatLogic.cardRows((1..100).map { step(it) }).size)
    }

    @Test fun `the server's run status joins the working line in plain words`() {
        val events = FakePiHost().fixture("events-claude-run.json")
        val first = RunStatus.parse(events[1])
        assertEquals("Running a command · 1 subagent", first.line()); assertEquals(372_000L, first.elapsedMs)
        assertEquals("2 background tasks", RunStatus.parse(events[2]).line())
        assertNull("nothing to add", RunStatus.parse(ev("""{"type":"run_status"}""")).line())
        assertEquals("Working · 6 min · Running a command · 1 subagent", ChatLogic.composerLine(null, true, 372, null, status = first.line())!!.text)
        assertEquals("an older server sends none", "Working · 7 s", ChatLogic.composerLine(null, true, 7, null)!!.text)
    }

    @Test fun `a run that paused for its subagents says so, and does not look ended`() {
        var t = Transcript(items = listOf(UserItem("u:1", "go"), step(1)), running = true)
        FakePiHost().fixture("events-claude-run.json").forEach { t = TranscriptReducer.applyEvent(t, it) }
        assertEquals(1, t.subagentsLeft)
        assertEquals(listOf("Waiting for 1 subagent to finish"), ChatLogic.rows(t, null).filterIsInstance<Row.Note>().map { it.text })
        t = TranscriptReducer.applyEvent(t, ev("""{"type":"agent_start"}"""))
        assertEquals(0, t.subagentsLeft)
        assertEquals("an older server says nothing: no line", 0, TranscriptReducer.applyEvent(Transcript(running = true), ev("""{"type":"agent_settled"}""")).subagentsLeft)
    }

    @Test fun `a stopped run says Stopped, once`() {
        val t = TranscriptReducer.applyEntry(Transcript(items = listOf(UserItem("u:1", "go"), step(1))), ev("""{"type":"message","id":"e3","message":{"role":"assistant","timestamp":9,"stopReason":"aborted","content":[]}}"""))
        assertTrue((t.items.last() as AssistantItem).stopMark)
        val rows = ChatLogic.rows(t.withItem(AssistantItem("a:local:stop:1", "", stop = "aborted")), null)
        assertEquals(listOf("Stopped"), rows.filterIsInstance<Row.Note>().map { it.text })
        assertTrue("the mark is not drawn as an empty reply", rows.none { it is Row.Message && it.item is AssistantItem })
        assertEquals("the stopped card does not say Work done", "Work", ChatLogic.workingLabel(rows.filterIsInstance<Row.Working>().single().state))
        assertEquals(WorkState.Unknown, rowsOf(UserItem("u:1", "go"), step(1, StepStatus.Stopped)).filterIsInstance<Row.Working>().single().state)
        // A step cut off with nothing after it reads as stopped too.
        assertEquals("Stopped", ChatLogic.tailNote(listOf(UserItem("u:1", "go"), step(1, StepStatus.Stopped))))
    }

    @Test fun `a turn that ends with no text says so`() {
        assertEquals(listOf("Ended without a reply"), rowsOf(UserItem("u:1", "go"), step(1), step(2)).filterIsInstance<Row.Note>().map { it.text })
        assertTrue("not while the run is live", rowsOf(UserItem("u:1", "go"), step(1), running = true).none { it is Row.Note })
        assertNull("a reply after the work", ChatLogic.tailNote(listOf(UserItem("u:1", "go"), step(1), text("a:1", 10))))
        assertNull("an error line is a reply of a kind", ChatLogic.tailNote(listOf(UserItem("u:1", "go"), step(1), AssistantItem("a:err", "", error = "The model didn't answer"))))
        assertNull("no work, nothing to say", ChatLogic.tailNote(listOf(UserItem("u:1", "go"))))
        val asking = dev.dickey.hearth.model.ApprovalCard("c1", "run a command", "ls", after = "t:1")
        assertTrue("a question waiting for Allow or Deny is not an ending", ChatLogic.rows(Transcript(items = listOf(UserItem("u:1", "go"), step(1))), null, approvals = listOf(asking)).none { it is Row.Note })
    }

    @Test fun `the timer starts from the person's last message when nobody said when the run began`() {
        assertEquals(1764579600000L, RunClock.fromItems(listOf(UserItem("u:1764579600000", "go"), step(1))))
        assertNull(RunClock.fromItems(listOf(UserItem("u:local:1", "go"))))
        assertNull(RunClock.fromItems(listOf(UserItem("u:5", "a test stamp, not a time"))))
    }

    // ---- 5. opening a chat in the middle of a streaming answer ----

    @Test fun `the text a message starts with is shown, and what is added follows it`() {
        var t = TranscriptReducer.applyEvent(Transcript(running = true), ev("""{"type":"message_start","message":{"role":"assistant","content":[{"type":"text","text":"The gate is "}]}}"""))
        assertEquals("The gate is ", (t.items.single() as AssistantItem).text)
        assertTrue((t.items.single() as AssistantItem).streaming)
        t = TranscriptReducer.applyEvent(t, ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"closed."}}"""))
        assertEquals("The gate is closed.", (t.items.single() as AssistantItem).text)
        // The finished message replaces the live text, as before.
        t = TranscriptReducer.applyEvent(t, ev("""{"type":"message_end","message":{"role":"assistant","timestamp":9,"content":[{"type":"text","text":"The gate is closed."}]}}"""))
        assertEquals(listOf("a:9:0"), t.items.map { it.key })
    }

    @Test fun `an empty start and a user's start change nothing`() {
        val t0 = Transcript(items = listOf(UserItem("u:1", "go")), running = true)
        assertEquals(t0.items, TranscriptReducer.applyEvent(t0, ev("""{"type":"message_start","message":{"role":"assistant","content":[]}}""")).items)
        assertEquals(t0, TranscriptReducer.applyEvent(t0, ev("""{"type":"message_start","message":{"role":"user","content":[{"type":"text","text":"go"}]}}""")))
    }

    @Test fun `text whose beginning was sent before the chat opened is marked as cut`() {
        val late = Transcript(running = true, joinedLate = true)
        val cut = TranscriptReducer.applyEvent(late, ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"closed since noon."}}"""))
        assertEquals("… closed since noon.", (cut.items.single() as AssistantItem).text)
        // Once a message starts while listening, nothing is missing.
        val started = TranscriptReducer.applyEvent(late, ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_start","contentIndex":0}}"""))
        assertFalse(started.joinedLate)
        val whole = TranscriptReducer.applyEvent(started, ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"Closed."}}"""))
        assertEquals("Closed.", (whole.items.single() as AssistantItem).text)
    }

    @Test fun `a chat opened in the middle of an answer that the server sends again from its start is not marked as cut`() {
        // 1.29 servers: attaching during a run is followed by the answer from its message_start, so nothing is missing.
        val late = Transcript(running = true, joinedLate = true)
        val empty = TranscriptReducer.applyEvent(late, ev("""{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
        assertFalse(empty.joinedLate)
        val text = TranscriptReducer.applyEvent(empty, ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"The shop is closed since noon."}}"""))
        assertEquals("The shop is closed since noon.", (text.items.single() as AssistantItem).text)
        // The start that already carries text (Hearth's own engine): the same.
        val seeded = TranscriptReducer.applyEvent(late, ev("""{"type":"message_start","message":{"role":"assistant","content":[{"type":"text","text":"The shop is "}]}}"""))
        val more = TranscriptReducer.applyEvent(seeded, ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"closed."}}"""))
        assertEquals("The shop is closed.", (more.items.single() as AssistantItem).text)
        // Someone else's start (the user's message) says nothing about the answer: an older server still gets the mark.
        val users = TranscriptReducer.applyEvent(late, ev("""{"type":"message_start","message":{"role":"user","content":[{"type":"text","text":"go"}]}}"""))
        val cut = TranscriptReducer.applyEvent(users, ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"closed."}}"""))
        assertEquals("… closed.", (cut.items.single() as AssistantItem).text)
    }
}
