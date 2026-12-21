package dev.dickey.hearth.feature

import dev.dickey.hearth.widget.WidgetReduce
import dev.dickey.hearth.widget.WidgetState
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Subagent work on the home-screen widget: a `subagent_status` frame becomes the widget's step, in plain
 * English, while the parent run is still going. Pure mapping only, like the other WidgetReduce tests.
 */
class WidgetSubagentTest {
    private fun frame(state: String, description: String = "Checking the bin day", step: String? = null, elapsedMs: Long = 1200) = buildJsonObject {
        put("type", "subagent_status"); put("sessionId", "s1"); put("callId", "c1")
        put("description", description); put("state", state); put("elapsedMs", elapsedMs)
        if (step != null) put("step", step)
    }

    @Test fun `running shows the description and its step`() {
        assertEquals("Checking the bin day — Looking up the schedule", WidgetReduce.subagentStepText(frame("running", step = "Looking up the schedule")))
    }

    @Test fun `running without a step shows just the description`() {
        assertEquals("Checking the bin day", WidgetReduce.subagentStepText(frame("running")))
        // a blank step is no step
        assertEquals("Checking the bin day", WidgetReduce.subagentStepText(frame("running", step = "  ")))
    }

    @Test fun `done and failed stay one-line steps`() {
        assertEquals("Checking the bin day — done", WidgetReduce.subagentStepText(frame("done")))
        assertEquals("Checking the bin day — failed", WidgetReduce.subagentStepText(frame("failed")))
    }

    @Test fun `queued and unknown states change nothing`() {
        assertNull(WidgetReduce.subagentStepText(frame("queued")))
        assertNull(WidgetReduce.subagentStepText(frame("paused")))
        assertNull(WidgetReduce.subagentStepText(frame("running", description = "  ")))
    }

    @Test fun `a subagent step keeps the run running and never idles it`() {
        var s = WidgetReduce.running(WidgetState(), "s1", 100, false)
        s = WidgetReduce.step(s, "s1", WidgetReduce.subagentStepText(frame("done"))!!, "tool", "subagent")
        assertEquals(WidgetState.Phase.Running, s.phase)
        assertEquals("Checking the bin day — done", s.step)
        assertEquals("subagent", s.tool)
        assertEquals(100, s.startedAt)
        assertNull(s.replyLine)
    }

    private fun subagent(callId: String, description: String, state: String = "running", step: String? = null, elapsedMs: Long = 1200) = buildJsonObject {
        put("type", "subagent_status"); put("sessionId", "s1"); put("callId", callId)
        put("description", description); put("state", state); put("elapsedMs", elapsedMs)
        if (step != null) put("step", step)
    }

    @Test fun `two different callIds both appear in first-seen order`() {
        var s = WidgetReduce.running(WidgetState(), "s1", 100, false)
        s = WidgetReduce.subagent(s, "s1", subagent("c1", "Checking the bin day", step = "Looking up the schedule"))
        s = WidgetReduce.subagent(s, "s1", subagent("c2", "Summarising the notes", step = "Reading the notes"))
        assertEquals(listOf("c1", "c2"), s.subagents.map { it.callId })
        assertEquals("Checking the bin day — Looking up the schedule", s.subagents[0].displayText)
        assertEquals("Summarising the notes — Reading the notes", s.subagents[1].displayText)
        assertEquals(WidgetState.Phase.Running, s.phase)
        assertEquals(100, s.startedAt)
    }

    @Test fun `a second frame for the same callId updates its step in place`() {
        var s = WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", step = "Looking up the schedule"))
        s = WidgetReduce.subagent(s, "s1", subagent("c2", "Summarising the notes"))
        s = WidgetReduce.subagent(s, "s1", subagent("c1", "Checking the bin day", step = "Confirming the day"))
        assertEquals(listOf("c1", "c2"), s.subagents.map { it.callId })
        assertEquals("Confirming the day", s.subagents[0].step)
        assertEquals("Checking the bin day — Confirming the day", s.subagents[0].displayText)
    }

    @Test fun `done and failed keep the entry and never idle the run`() {
        var s = WidgetReduce.running(WidgetState(), "s1", 100, false)
        s = WidgetReduce.subagent(s, "s1", subagent("c1", "Checking the bin day", state = "done"))
        assertEquals(1, s.subagents.size)
        assertEquals("Checking the bin day — done", s.subagents.single().displayText)
        assertEquals(WidgetState.Phase.Running, s.phase)
        s = WidgetReduce.subagent(s, "s1", subagent("c1", "Checking the bin day", state = "failed"))
        assertEquals(1, s.subagents.size)
        assertEquals("failed", s.subagents.single().state)
        assertEquals("Checking the bin day — failed", s.subagents.single().displayText)
        assertEquals(WidgetState.Phase.Running, s.phase)
    }

    @Test fun `queued shows waiting`() {
        val s = WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", state = "queued"))
        assertEquals(1, s.subagents.size)
        assertEquals("Checking the bin day — waiting", s.subagents.single().displayText)
    }

    @Test fun `a missing state defaults to running and an unknown state shows just the description`() {
        val noState = buildJsonObject { put("callId", "c1"); put("description", "Checking the bin day") }
        val s = WidgetReduce.subagent(WidgetState(), "s1", noState)
        assertEquals("running", s.subagents.single().state)
        assertEquals("Checking the bin day", s.subagents.single().displayText)
        val unknown = WidgetReduce.subagent(WidgetState(), "s1", subagent("c2", "Checking the bin day", state = "paused"))
        assertEquals("Checking the bin day", unknown.subagents.single().displayText)
    }

    @Test fun `running on a new session clears the subagent list`() {
        var s = WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day"))
        assertTrue(s.subagents.isNotEmpty())
        s = WidgetReduce.running(s, "s2", 200, false)
        assertTrue(s.subagents.isEmpty())
        assertEquals("s2", s.sessionId)
    }

    @Test fun `idle clears the subagent list`() {
        var s = WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day"))
        s = WidgetReduce.idle(s, "s1", "Done.", 50)
        assertTrue(s.subagents.isEmpty())
        assertEquals(WidgetState.Phase.Idle, s.phase)
    }

    @Test fun `a parent step does not clear the subagent list`() {
        var s = WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", step = "Looking up the schedule"))
        s = WidgetReduce.step(s, "s1", "Reading a file", "read", "read")
        assertEquals(listOf("c1"), s.subagents.map { it.callId })
        assertEquals("Reading a file", s.step)
    }

    @Test fun `missing callId or description leaves the state unchanged`() {
        val s = WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day"))
        val noCallId = buildJsonObject { put("description", "Checking the bin day"); put("state", "running") }
        assertSame(s, WidgetReduce.subagent(s, "s1", noCallId))
        val noDescription = buildJsonObject { put("callId", "c2"); put("state", "running") }
        assertSame(s, WidgetReduce.subagent(s, "s1", noDescription))
        val blankCallId = buildJsonObject { put("callId", "  "); put("description", "Checking the bin day"); put("state", "running") }
        assertSame(s, WidgetReduce.subagent(s, "s1", blankCallId))
    }

    @Test fun `meta shows elapsed for running and plain Running with none`() {
        assertEquals("2:14", WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", elapsedMs = 134000)).subagents.single().meta)
        assertEquals("2:14", WidgetReduce.subagent(WidgetState(), "s1", frame("running", elapsedMs = 134000)).subagents.single().meta)
        assertEquals("Running", WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", elapsedMs = 0)).subagents.single().meta)
    }

    @Test fun `meta shows Done and Failed with elapsed, plain words with none`() {
        assertEquals("Done · 2:14", WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", state = "done", elapsedMs = 134000)).subagents.single().meta)
        assertEquals("Done", WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", state = "done", elapsedMs = 0)).subagents.single().meta)
        assertEquals("Failed · 2:14", WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", state = "failed", elapsedMs = 134000)).subagents.single().meta)
        assertEquals("Failed", WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", state = "failed", elapsedMs = 0)).subagents.single().meta)
    }

    @Test fun `meta for queued ignores elapsed and unknown states are capitalised`() {
        assertEquals("Queued", WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", state = "queued", elapsedMs = 134000)).subagents.single().meta)
        assertEquals("Paused", WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", state = "paused", elapsedMs = 134000)).subagents.single().meta)
    }

    @Test fun `subagent() stores elapsedMs and updates it on a later frame for the same callId`() {
        var s = WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", elapsedMs = 1200))
        assertEquals(1200, s.subagents.single().elapsedMs)
        s = WidgetReduce.subagent(s, "s1", subagent("c2", "Summarising the notes", elapsedMs = 5000))
        s = WidgetReduce.subagent(s, "s1", subagent("c1", "Checking the bin day", elapsedMs = 134000))
        assertEquals(listOf("c1", "c2"), s.subagents.map { it.callId })
        assertEquals(134000, s.subagents[0].elapsedMs)
        assertEquals(5000, s.subagents[1].elapsedMs)
    }

    @Test fun `subagent() without elapsedMs defaults to 0 and negative values are clamped`() {
        val noElapsed = buildJsonObject { put("callId", "c1"); put("description", "Checking the bin day"); put("state", "running") }
        assertEquals(0, WidgetReduce.subagent(WidgetState(), "s1", noElapsed).subagents.single().elapsedMs)
        assertEquals(0, WidgetReduce.subagent(WidgetState(), "s1", subagent("c1", "Checking the bin day", elapsedMs = -500)).subagents.single().elapsedMs)
    }

    @Test fun `the list is capped at four, dropping the oldest`() {
        var s = WidgetState()
        for (i in 1..5) s = WidgetReduce.subagent(s, "s1", subagent("c$i", "Task $i"))
        assertEquals(listOf("c2", "c3", "c4", "c5"), s.subagents.map { it.callId })
    }
}
