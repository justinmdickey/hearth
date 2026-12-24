package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.*
import dev.dickey.hearth.model.ApprovalCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The words, the counting and the parts of the steps sheet: the same as on the desktop. */
class StepsLogicTest {
    private fun s(n: Int, name: String = "bash", input: String = """{"command":"ls"}""", status: StepStatus = StepStatus.Done, output: String? = null, from: Long? = null, to: Long? = null) =
        StepItem("t:$n", if (name == "thinking") StepKind.Thought else StepKind.Tool, name, input, output, status, from, to)
    private fun work(vararg i: ChatItem, state: WorkState = WorkState.Done, before: Int = 0, subs: Map<String, SubagentStatus> = emptyMap()) = Row.Working("working:${i.first().key}", i.toList(), state, before, subs)
    private fun line(name: String, input: String, status: StepStatus = StepStatus.Done) = StepsLogic.line(s(1, name, input, status))
    private fun cmd(c: String) = line("bash", kotlinx.serialization.json.JsonObject(mapOf("command" to kotlinx.serialization.json.JsonPrimitive(c))).toString())

    @Test fun `a step says what it did in plain words`() {
        assertEquals("Ran a command", cmd("ls")); assertEquals("Running a command", line("Bash", """{"command":"ls"}""", StepStatus.Running))
        assertEquals("Read list.md", line("read", """{"path":"docs/list.md"}""")); assertEquals("Wrote a.kt", line("Write", """{"file_path":"/x/a.kt"}""")); assertEquals("Editing a.kt", line("edit", """{"path":"a.kt"}""", StepStatus.Running))
        assertEquals("Searched · twine", line("grep", """{"pattern":"twine"}""")); assertEquals("Listed files", line("ls", "{}"))
        assertEquals("Searched the web · bulbs", line("web_search", """{"query":"bulbs"}""")); assertEquals("Read example.org", line("web_fetch", """{"url":"https://www.example.org/a?b"}"""))
        assertEquals("Worked with a subagent", line("Task", "{}")); assertEquals("Water the beds", line("water_the-beds", "{}")); assertEquals("Worked", line("", ""))
        assertEquals("Ran a command · failed", StepsLogic.title(s(1, status = StepStatus.Failed))); assertEquals("Ran a command · stopped", StepsLogic.title(s(1, status = StepStatus.Stopped)))
    }

    @Test fun `a web search is named once in its row`() {
        val w = s(1, "web_search", """{"query":"bulbs"}""", StepStatus.Failed)
        assertEquals("Searched the web · failed", StepsLogic.rowTitle(w)); assertEquals("bulbs", StepsLogic.about(w))
        assertEquals("Read example.org", StepsLogic.rowTitle(s(2, "web_fetch", """{"url":"https://example.org/a"}""")))
        assertEquals("the line in the chat has nothing under it", "Searching the web · bulbs · step 1", StepsLogic.says(work(w.copy(status = StepStatus.Running), state = WorkState.Live)))
    }

    @Test fun `Copy, Retry and Read aloud come once the turn has ended`() {
        fun at(running: Boolean, left: Int = 0, vararg i: ChatItem) = ChatLogic.rows(Transcript(running = running, items = i.toList(), subagentsLeft = left), null).let { rows -> ChatLogic.actionsAt(rows, running || left > 0).let { if (it < 0) null else rows[it].key } }
        val turn = arrayOf<ChatItem>(UserItem("u:1", "go"), s(1), AssistantItem("a:1", "Looking."))
        assertNull(at(true, 0, *turn)); assertNull("it goes on by itself", at(false, 1, *turn)); assertEquals("a:1", at(false, 0, *turn))
        assertEquals("the turn before keeps them", "a:1", at(true, 0, *turn, UserItem("u:2", "and now?")))
        assertNull(at(true, 0, *turn, UserItem("u:2", "and now?"), AssistantItem("a:2", "Next.")))
    }

    @Test fun `only a command that is nothing but tests is called tests`() {
        for (c in listOf("npm test", "cd app && ./gradlew test --info", "cd app\npytest -q", "cargo test")) assertEquals(c, "Ran tests", cmd(c))
        for (c in listOf("npm test && rm x", "npm testing", "echo npm test", "npm test | tail", "cd app && npm test; ls", "npm test & ls")) assertEquals(c, "Ran a command", cmd(c))
    }

    @Test fun `finished work counts what is known to have ended, three things at most`() {
        assertEquals("Ran 2 commands, changed 1 file, read 1 file", StepsLogic.says(work(s(1), s(2), s(3, "edit", """{"path":"a"}"""), s(4, "edit", """{"path":"a"}"""), s(5, "read", """{"path":"b"}"""), s(6, "grep", "{}"))))
        assertEquals("a change that failed changed nothing", "Read 1 file, searched files, looked on the web", StepsLogic.says(work(s(1, "edit", """{"path":"a"}""", StepStatus.Failed), s(2, "read", """{"path":"b"}"""), s(3, "ls", "{}"), s(4, "web_search", "{}"))))
        assertEquals("Work · 1 step", StepsLogic.says(work(s(1, status = StepStatus.Stopped), state = WorkState.Unknown)))
        assertEquals("Work done · 1 step", StepsLogic.says(work(s(1, "edit", """{"path":"a"}""", StepStatus.Failed))))
        assertEquals("Used 1 tool", StepsLogic.says(work(s(1, "water", "{}"))))
    }

    @Test fun `live work says what happens now, counted from the last message`() {
        val run = s(3, input = """{"command":"npm test"}""", status = StepStatus.Running)
        assertEquals("Running tests · step 7", StepsLogic.says(work(s(1), s(2, "thinking"), run, state = WorkState.Live, before = 5)))
        assertEquals("between two steps", "Working · step 1", StepsLogic.says(work(s(1), state = WorkState.Live)))
        val sub = SubagentStatus("9", "Beds", SubagentState.Running)
        val w = work(s(1), s(9, "task", "{}", StepStatus.Running), state = WorkState.Live, subs = mapOf("9" to sub))
        assertEquals("Working with 1 subagent · step 2", StepsLogic.says(w)); assertEquals(listOf(sub), StepsLogic.going(w))
    }

    @Test fun `steps are counted on over a line that was cut by an answer`() {
        val long = AssistantItem("a:1", "x".repeat(2_000), stop = "stop")
        val rows = ChatLogic.rows(Transcript(running = true, items = listOf(UserItem("u:0", "a"), s(1), AssistantItem("a:0", "ok"), UserItem("u:1", "b"), s(2), s(3), long, s(4, status = StepStatus.Running))), null).filterIsInstance<Row.Working>()
        assertEquals(listOf(0, 0, 2), rows.map { it.before }); assertEquals("Running a command · step 3", StepsLogic.says(rows.last()))
    }

    @Test fun `how long it took, only where both ends are known`() {
        val sp = "\u00a0"
        assertEquals(listOf(null, "9${sp}s", "1${sp}min", "2${sp}min${sp}14${sp}s", "1${sp}h", "1${sp}h${sp}5${sp}min"), listOf(999L, 9_000L, 60_000L, 134_000L, 3_600_000L, 3_900_000L).map(StepsLogic::lasted))
        assertEquals("Ran 2 commands\u00a0· 9${sp}s", StepsLogic.headline(work(s(1, from = 0), s(2, to = 9_000))))
        assertEquals("Ran 2 commands", StepsLogic.headline(work(s(1, from = 0, to = 9_000), s(2))))
        assertNull(StepsLogic.took(work(s(1, from = 0, to = 9_000), state = WorkState.Live)))
    }

    @Test fun `failures are counted and found`() {
        val w = work(s(1), s(2, status = StepStatus.Failed), s(3, "task", "{}"), subs = mapOf("3" to SubagentStatus("3", "Beds", SubagentState.Failed)))
        assertEquals("2 failed", StepsLogic.errors(w)); assertEquals(listOf("t:2", "t:3"), StepsLogic.failures(w)); assertNull(StepsLogic.errors(work(s(1))))
    }

    @Test fun `a change is shown as what went and what came`() {
        val p = StepsLogic.parts(s(1, "edit", """{"path":"x/list.md","edits":[{"oldText":"a\nb\nc\n","newText":"a\nB\nB2\nc\n"},{"oldText":"q","newText":""}]}"""))
        val ch = p.single() as StepPart.Change
        assertEquals("list.md", ch.file); assertEquals(" a\n-b\n+B\n+B2\n c\n…\n-q", ch.copy)
        assertEquals(listOf(DiffKind.Context, DiffKind.Del, DiffKind.Add, DiffKind.Add, DiffKind.Context, DiffKind.Hunk, DiffKind.Del), ch.lines.map { it.kind })
        assertEquals("the same twice changes nothing", listOf(DiffKind.Context), StepsLogic.changed("a", "a").map { it.kind })
        assertEquals(listOf(StepPart.Words("Written", "hi\n")), StepsLogic.parts(s(1, "write", """{"path":"a","content":"hi\n"}""")))
    }

    @Test fun `about a command is what ran, not where, and nothing hidden stays hidden`() {
        assertEquals("make beds", StepsLogic.about(s(1, input = """{"command":"cd garden\nmake beds\nls"}""")))
        assertEquals("cd garden", StepsLogic.about(s(1, input = """{"command":"cd garden"}""")))
        assertTrue(StepsLogic.about(s(1, input = """{"command":"ls \u202e x"}"""))!!.none { it == '\u202e' })
        assertEquals("what is not JSON is the command itself", "ls -l", StepsLogic.about(s(1, input = "ls -l")))
    }

    @Test fun `a long output starts short, Copy has all of it, and no piece is too big`() {
        val out = (1..900).joinToString("\n") { "line $it" }; val w = work(s(1, output = out))
        fun drawn(c: List<StepCell>) = c.filterIsInstance<StepCell.PartLines>().filter { it.n == 1 }.flatMap { it.lines }.map { it.text }
        val short = StepsLogic.cells(w, setOf("t:1")); val all = StepsLogic.cells(w, setOf("t:1"), setOf(StepsLogic.whole("t:1", 1)))
        assertEquals(200, drawn(short).size); assertEquals(1, short.count { it is StepCell.ShowAll }); assertEquals(out.lines(), drawn(all)); assertEquals(0, all.count { it is StepCell.ShowAll })
        assertEquals(out, short.filterIsInstance<StepCell.PartHead>()[1].part.copy)
        val one = "\uD83C\uDF31".repeat(30_000)
        val cells = StepsLogic.cells(work(s(1, output = "x$one")), setOf("t:1"), setOf(StepsLogic.whole("t:1", 1)))
        assertEquals("x$one", drawn(cells).joinToString("")); assertTrue(drawn(cells).all { it.length <= 5_000 && !Character.isHighSurrogate(it.last()) })
    }

    @Test fun `closed steps are one cell each, and a step without output says so`() {
        val w = work(s(1), s(2, status = StepStatus.Running), AssistantItem("a:1", "Next."), state = WorkState.Live)
        assertEquals(3, StepsLogic.cells(w).size)
        assertEquals("No output yet", (StepsLogic.cells(w, setOf("t:2")).filterIsInstance<StepCell.Empty>().single()).words)
        assertEquals("No output", (StepsLogic.cells(w, setOf("t:1")).filterIsInstance<StepCell.Empty>().single()).words)
    }

    @Test fun `the open sheet stays with its work`() {
        val was = work(s(3), state = WorkState.Live)
        assertEquals("it went on", 2, StepsLogic.follow(was, listOf(work(s(3), s(4))))!!.items.size)
        assertEquals("it became a part of the line above", "working:t:1", StepsLogic.follow(was, listOf(work(s(1), s(3))))!!.key)
        assertNull("another chat", StepsLogic.follow(was, listOf(work(s(8)))))
        assertNull("another chat that works too", StepsLogic.follow(was, listOf(work(s(8), state = WorkState.Live))))
        assertEquals("its live thought was stored under another key", "working:k:9:0", StepsLogic.follow(Row.Working("working:k:live", listOf(s(0, "thinking").copy(key = "k:live")), WorkState.Live), listOf(work(s(8)), Row.Working("working:k:9:0", listOf(s(0, "thinking").copy(key = "k:9:0")), WorkState.Live)))!!.key)
    }

    @Test fun `what waits for Allow stands in the chat after its work`() {
        val card = ApprovalCard(id = "x", summary = "Run a command", detail = "ls", after = "t:1")
        val rows = ChatLogic.rows(Transcript(running = true, items = listOf(UserItem("u:1", "go"), s(1, status = StepStatus.Running))), null, setOf("working:t:1"), approvals = listOf(card))
        assertTrue(rows.toString(), rows.indexOfFirst { it is Row.Approval } == rows.indexOfFirst { it is Row.Working } + 1)
    }

    @Test fun `stored steps know when the first began and the last ended`() {
        val call = { id: String -> """{"type":"toolCall","id":"$id","name":"bash","arguments":{"command":"ls"}}""" }
        fun entry(id: String, at: String, m: String) = dev.dickey.hearth.net.parseObject("""{"type":"message","id":"$id","timestamp":"2026-01-02T10:00:$at.000Z","message":$m}""")!!
        fun result(id: String) = """{"role":"toolResult","toolCallId":"$id","toolName":"bash","content":[{"type":"text","text":"ok"}],"isError":false}"""
        val t = TranscriptReducer.fromEntries(listOf(entry("e1", "00", """{"role":"assistant","timestamp":1,"content":[${call("a")},${call("b")}]}"""), entry("e2", "04", result("a")), entry("e3", "09", result("b"))))
        val (a, b) = t.items.filterIsInstance<StepItem>()
        assertEquals(9_000L, b.endedAt!! - a.startedAt!!); assertNull(a.endedAt); assertNull(b.startedAt)
    }
}
