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

/** Issue #4: the live widget names its state in plain English (Working, Needs you, Done) and never shows a raw tool name. */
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
            onNode(hasText("Needs you")).assertExists(); onNode(hasText("Waiting for your OK")).assertExists()
        }
        live(WidgetState(WidgetState.Phase.Idle, "s1", replyLine = "Fixed the drawer test.", replyAt = 5)) {
            onNode(hasText("Done")).assertExists(); onNode(hasText("Fixed the drawer test.")).assertExists()
        }
        // nothing has run yet: no chip, no false "Done"
        live(WidgetState()) { onNode(hasText("Tap to open")).assertExists() }
    }

    @Test fun `a project that is shipping or ready to ship shows when no chat is working`() {
        val ship = dev.dickey.hearth.widget.WidgetWork("shipping", "Week planner", "Step 2 of 3", "Name it", "c6")
        live(WidgetState(WidgetState.Phase.Idle, "s1", replyLine = "Fixed the drawer test.", replyAt = 5, profile = "Personal", work = ship)) {
            onNode(hasText("Shipping")).assertExists(); onNode(hasText("Step 2 of 3")).assertExists(); onNode(hasText("Name it")).assertExists()
            onNode(hasText("Personal · Week planner")).assertExists(); onNode(hasText("Done")).assertDoesNotExist()
        }
        live(WidgetState(profile = "Personal", work = dev.dickey.hearth.widget.WidgetWork("ready", "Soda tracker", "5 files changed", "Checks passed · tap to open"))) {
            onNode(hasText("Ready to ship")).assertExists(); onNode(hasText("5 files changed")).assertExists(); onNode(hasText("Checks passed · tap to open")).assertExists()
        }
        // A chat that is working or asking comes first.
        live(WidgetState(WidgetState.Phase.NeedsInput, "s1", startedAt = 1, work = ship)) { onNode(hasText("Needs you")).assertExists(); onNode(hasText("Shipping")).assertDoesNotExist() }
        live(WidgetState(WidgetState.Phase.Running, "s1", "Running a command", startedAt = 1, work = ship)) { onNode(hasText("Working")).assertExists(); onNode(hasText("Shipping")).assertDoesNotExist() }
    }

    @Test fun `the widget body is the plain step, never the tool id`() {
        live(WidgetState(WidgetState.Phase.Running, "s1", "Running a command", "tool", "bash", startedAt = 1), DpSize(300.dp, 300.dp)) {
            onNode(hasText("Running a command")).assertExists()
            onNode(hasText("bash")).assertDoesNotExist()
        }
    }
}