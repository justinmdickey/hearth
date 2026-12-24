package dev.dickey.hearth.feature

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.StepsContent
import dev.dickey.hearth.feature.chat.StepsOpen
import dev.dickey.hearth.feature.chat.StepText
import dev.dickey.hearth.feature.chat.SubagentCardLogic
import dev.dickey.hearth.feature.chat.SubagentCardView
import dev.dickey.hearth.feature.chat.SubagentState
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Subagent status cards: the four states plus the mandatory fallback to a plain step. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class SubagentCardTest {
    @get:Rule val rule = createComposeRule()

    private fun event(json: String) = TranscriptReducer.applyEvent(Transcript(), parseObject(json)!!)

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) = rule.setContent {
        HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { content() }
    }

    private val running = """{"type":"subagent_status","sessionId":"s1","callId":"c1","description":"Colour exploration mockup","state":"running","elapsedMs":134000,"step":"Re-running the flaky gauge integration test"}"""
    private val done = """{"type":"subagent_status","sessionId":"s1","callId":"c2","description":"Colour exploration mockup","state":"done","elapsedMs":392000,"result":"Landing brief updated."}"""
    private val failed = """{"type":"subagent_status","sessionId":"s1","callId":"c3","description":"Rewrite the changelog","state":"failed","elapsedMs":600000,"error":"Hit the time limit."}"""

    @Test fun `a running frame carries description and step into the card`() {
        val t = event(running)
        val s = t.subagentStatuses["c1"]!!
        assertEquals(SubagentState.Running, s.state)
        assertEquals("Colour exploration mockup", s.description)
        assertEquals("Re-running the flaky gauge integration test", s.step)
        assertEquals("2:14", SubagentCardLogic.meta(s))
    }

    @Test fun `the running card renders the description and the step line`() {
        val s = event(running).subagentStatuses["c1"]!!
        show { SubagentCardView(s, {}) }
        rule.onNodeWithText("Colour exploration mockup").assertExists()
        rule.onNodeWithText("Re-running the flaky gauge integration test").assertExists()
        rule.onNodeWithText("2:14").assertExists()
    }

    @Test fun `the done card shows the result behind the chevron`() {
        val s = event(done).subagentStatuses["c2"]!!
        show { SubagentCardView(s, {}) }
        rule.onNodeWithText("Done · 6:32").assertExists()
        // The result is collapsed until the "Result" chevron is tapped.
        rule.onNodeWithText("Result").performClick()
        rule.onNodeWithText("Landing brief updated.").assertExists()
    }

    @Test fun `the failed card shows the error and a Retry that sends the description`() {
        val s = event(failed).subagentStatuses["c3"]!!
        var sent: String? = null
        show { SubagentCardView(s) { sent = s.description } }
        rule.onNodeWithText("Hit the time limit.").assertExists()
        rule.onNodeWithText("Retry").performClick()
        assertEquals("Rewrite the changelog", sent)
    }

    @Test fun `unknown state or missing fields fall back to a plain step`() {
        val junk = event("""{"type":"subagent_status","sessionId":"s1","callId":"c9","description":"x","state":"napping"}""")
        assertTrue(junk.subagentStatuses.isEmpty())
        val noDesc = event("""{"type":"subagent_status","sessionId":"s1","callId":"c9","state":"done"}""")
        assertTrue(noDesc.subagentStatuses.isEmpty())
        assertFalse(SubagentCardLogic.renderable(noDesc.subagentStatuses["c9"]))
        val step = StepItem("t:call_9", StepKind.Tool, "subagent", status = StepStatus.Done)
        assertEquals("Worked with a subagent", StepText.title(step))
        val work = Row.Working("w", listOf(step))
        show { StepsContent(StepsOpen(work), work, 0L) }
        rule.onNodeWithText("Worked with a subagent").assertExists()
    }

    @Test fun `an older status frame is replaced and mmss formats`() {
        var t = event(running)
        t = TranscriptReducer.applyEvent(t, parseObject("""{"type":"subagent_status","sessionId":"s1","callId":"c1","description":"Colour exploration mockup","state":"done","elapsedMs":61000}""")!!)
        assertEquals(SubagentState.Done, t.subagentStatuses["c1"]!!.state)
        assertEquals("1:01", SubagentCardLogic.mmss(61_000)!!)
        assertEquals(null, SubagentCardLogic.mmss(null))
    }
}