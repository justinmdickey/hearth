package dev.dickey.hearth.feature

import dev.dickey.hearth.widget.WidgetReduce
import dev.dickey.hearth.widget.WidgetState
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Subagent work on the home-screen widget: a `subagent_status` frame becomes the widget's step, in plain
 * English, while the parent run is still going. Pure mapping only, like the other WidgetReduce tests.
 */
class WidgetSubagentTest {
    private fun frame(state: String, description: String = "Checking the bin day", step: String? = null) = buildJsonObject {
        put("type", "subagent_status"); put("sessionId", "s1"); put("callId", "c1")
        put("description", description); put("state", state); put("elapsedMs", 1200)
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
}
