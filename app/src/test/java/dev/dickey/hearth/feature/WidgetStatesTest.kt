package dev.dickey.hearth.feature

import android.content.Intent
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.testing.unit.runGlanceAppWidgetUnitTest
import androidx.glance.testing.unit.hasText
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.StepText
import dev.dickey.hearth.widget.LiveContent
import dev.dickey.hearth.widget.WidgetState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Issue #4: the live widget names its state in plain English (Working, Waiting on you, Done) and never shows a raw tool name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WidgetStatesTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val open get() = Intent()

    private fun live(st: WidgetState, size: DpSize = DpSize(160.dp, 160.dp), check: androidx.glance.appwidget.testing.unit.GlanceAppWidgetUnitTest.() -> Unit) = runGlanceAppWidgetUnitTest {
        setContext(ctx); setAppWidgetSize(size)
        provideComposable { LiveContent(st, open, timeText = { "12:04 PM" }) { androidx.glance.text.Text("elapsed") } }
        check()
    }

    private fun step(tool: String, kind: StepKind, input: String = "{}") = StepItem("x", kind, tool, input = input, status = StepStatus.Running)

    @Test fun `plain phrases replace raw tool names`() {
        assertEquals("Running a command", StepText.plain(step("bash", StepKind.Tool)))
        assertEquals("Reading a file", StepText.plain(step("read", StepKind.Tool)))
        assertEquals("Editing a file", StepText.plain(step("edit", StepKind.Tool)))
        assertEquals("Looking around", StepText.plain(step("grep", StepKind.Tool)))
        assertEquals("Thinking", StepText.plain(step("thinking", StepKind.Thought)))
        assertEquals("Searching the web", StepText.plain(step("web_search", StepKind.Search)))
        assertEquals("Looking up lentil stew", StepText.plain(step("web_search", StepKind.Search, """{"query":"lentil stew"}""")))
        assertEquals("Reading example.org", StepText.plain(step("web_fetch", StepKind.Read, """{"url":"https://www.example.org/a/b"}""")))
        assertEquals("Opening a page", StepText.plain(step("web_fetch", StepKind.Read)))
        // an unknown tool still reads as a sentence, not a stack trace
        assertEquals("Some new tool", StepText.plain(step("some_new_tool", StepKind.Tool)))
    }

    @Test fun `each state says what it is in the chip`() {
        live(WidgetState(WidgetState.Phase.Running, "s1", "Running a command", "tool", "bash", startedAt = 1)) {
            onNode(hasText("Working")).assertExists()
        }
        live(WidgetState(WidgetState.Phase.NeedsInput, "s1", startedAt = 1)) {
            onNode(hasText("Waiting on you")).assertExists(); onNode(hasText("Waiting for your OK")).assertExists()
        }
        live(WidgetState(WidgetState.Phase.Idle, "s1", replyLine = "Fixed the drawer test.", replyAt = 5)) {
            onNode(hasText("Done")).assertExists(); onNode(hasText("Fixed the drawer test.")).assertExists()
        }
        // nothing has run yet: no chip, no false "Done"
        live(WidgetState()) { onNode(hasText("Tap to open")).assertExists() }
    }

    @Test fun `the widget body is the plain step, never the tool id`() {
        live(WidgetState(WidgetState.Phase.Running, "s1", "Running a command", "tool", "bash", startedAt = 1), DpSize(300.dp, 300.dp)) {
            onNode(hasText("Running a command")).assertExists()
            onNode(hasText("bash")).assertDoesNotExist()
        }
    }
}