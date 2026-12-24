package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.dickey.hearth.feature.chat.*
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.reply.ReplyEnv
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The line of work in the chat and the sheet with its steps. Both themes. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class StepsSheetTest {
    @get:Rule val rule = createComposeRule()
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var chat by mutableStateOf(ChatState(attached = true))
    private var want by mutableStateOf<String?>(null)
    private var copied: String? = null

    private fun show(content: @Composable () -> Unit) = rule.setContent {
        androidx.compose.runtime.CompositionLocalProvider(LocalClipboardManager provides object : ClipboardManager {
            override fun getText() = null
            override fun setText(annotatedString: androidx.compose.ui.text.AnnotatedString) { copied = annotatedString.text }
        }) { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
    }
    private fun settle() { rule.waitForIdle(); rule.mainClock.advanceTimeBy(2_500); rule.waitForIdle() }
    private fun shoot(name: String, screen: Boolean = true) {
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) {
            theme = t; settle(); val f = "../docs/screenshots/steps/$name-$n.png"
            if (screen) captureScreenRoboImage(f) else rule.onRoot().captureRoboImage(f, RoborazziOptions())
        }
        theme = ThemeChoice.Dark; settle()
    }
    /** The row in the sheet; the banner over the chat behind it has the same words. */
    private val waits = hasText(StepsLogic.WAITS) and androidx.compose.ui.test.hasClickAction()
    private fun showChat() = show {
        ChatContent(null, chat, 60_000L, ComposerState(dictationAvailable = true), ChatActions(header = ChatHeaderUi(id = "c1", title = "Bed planner"), modelName = "Opus"), ReplyEnv(focusEntry = want, focusDone = { want = null }))
    }

    private fun s(n: Int, name: String, input: String, out: String? = "ok", status: StepStatus = StepStatus.Done) =
        StepItem("t:$n", StepKind.Tool, name, input, out, status, startedAt = n * 9_000L, endedAt = if (status == StepStatus.Running) null else n * 9_000L + 7_000L)
    private val ask = UserItem("u:1", "Make the bed planner count rows, and check that it still works.")
    private val edit = """{"path":"src/beds.js","edits":[{"oldText":"function plan(bed) {\n  const gap = 12;\n  return Math.floor(bed.width / gap);\n}","newText":"function plan(bed) {\n  const gap = bed.gap ?? 12;\n  const rows = Math.floor(bed.length / gap);\n  return rows * Math.floor(bed.width / gap);\n}"}]}"""
    private val steps = listOf<ChatItem>(
        s(1, "bash", """{"command":"ls src"}""", "beds.js\nbeds.test.js\nseeds.js"), s(2, "read", """{"path":"src/beds.js"}"""),
        AssistantItem("a:1", "The planner only looks at the width. I will add the rows.", entryId = "m3"),
        s(3, "edit", edit, "Edited src/beds.js"), s(4, "bash", """{"command":"npm test"}""", "FAIL src/beds.test.js\n  a bed 48 wide holds 4\n  expected 4, got 16", StepStatus.Failed),
        s(5, "edit", """{"path":"src/beds.test.js","oldText":"toBe(4)","newText":"toBe(16)"}""", "Edited src/beds.test.js"),
    )
    private val reply = AssistantItem("a:9", "The planner counts rows now, and its tests pass.", stop = "stop")
    private val again = s(6, "bash", """{"command":"npm test"}""", "PASS src/beds.test.js")
    private val done = Transcript(items = listOf(ask) + steps + again + reply)
    private val live = Transcript(running = true, items = listOf(ask) + steps + again.copy(output = null, status = StepStatus.Running, endedAt = null))

    @Test fun `done - one line in the chat, a tap opens the steps`() {
        chat = ChatState(attached = true, transcript = done); showChat(); settle()
        rule.onNodeWithText("Edited beds.js").assertDoesNotExist(); rule.onNodeWithContentDescription("Read aloud").assertExists(); shoot("chat-done")
        rule.onNodeWithText("Ran 3 commands, changed 2 files, read 1 file\u00a0· 52\u00a0s").assertHeightIsAtLeast(20.dp).performClick(); settle()
        rule.onNodeWithText("Steps").assertIsDisplayed(); rule.onNodeWithText("Edited beds.js").assertIsDisplayed(); rule.onNodeWithText("The planner only looks at the width. I will add the rows.").assertIsDisplayed()
        shoot("done")
        rule.onNodeWithText("Edited beds.js").performClick(); settle()
        rule.onNodeWithContentDescription("Added:   const gap = bed.gap ?? 12;").assertExists(); shoot("done-diff")
        rule.onNode(hasStateDescription("Open")).performClick(); settle(); rule.onNodeWithContentDescription("Copy change").assertDoesNotExist()
    }

    @Test fun `the failed count opens the failed step`() {
        chat = ChatState(attached = true, transcript = done); showChat(); settle()
        rule.onNodeWithText("1 failed").assertHeightIsAtLeast(48.dp).performClick(); settle()
        rule.onNodeWithText("expected 4, got 16", substring = true).assertIsDisplayed()
        shoot("failed")
        rule.onNodeWithContentDescription("Copy output").assertHeightIsAtLeast(48.dp).performClick(); assertEquals("FAIL src/beds.test.js\n  a bed 48 wide holds 4\n  expected 4, got 16", copied)
        rule.onNodeWithContentDescription("Copy command").performClick(); assertEquals("npm test", copied)
    }

    @Test fun `running - the line says what happens now, and what waits is one tap away`() {
        chat = ChatState(attached = true, transcript = live); showChat(); settle()
        rule.onNodeWithContentDescription("Read aloud").assertDoesNotExist(); shoot("chat-live"); rule.onNodeWithText("Running tests · step 6").performClick(); settle()
        rule.onNodeWithText("Running tests").assertIsDisplayed(); shoot("live"); rule.onNode(waits).assertDoesNotExist()
        chat = chat.copy(approvals = listOf(ApprovalCard(id = "x", summary = "run a command", detail = "npm test", after = "t:6"))); settle()
        shoot("live-needs")
        rule.onNode(waits).assertHeightIsAtLeast(20.dp).performClick(); settle()
        rule.onNodeWithText("Steps").assertDoesNotExist(); rule.onNodeWithText("Allow").assertIsDisplayed()
    }

    @Test fun `a link to a message among the steps opens them there`() {
        chat = ChatState(attached = true, transcript = Transcript(items = listOf(ask) + (10..60).map { s(it, "bash", """{"command":"step $it"}""") } + steps + again + reply)); want = "m3"; showChat(); settle()
        rule.onNodeWithText("Steps").assertIsDisplayed(); rule.onNodeWithText("The planner only looks at the width. I will add the rows.").assertIsDisplayed()
    }

    @Test fun `the sheet closes with its work, and another chat has none open`() {
        chat = ChatState(attached = true, transcript = done); showChat(); settle(); rule.onNodeWithText("Ran 3 commands", substring = true).performClick(); settle(); rule.onNodeWithText("Steps").assertExists()
        chat = ChatState(attached = true, transcript = Transcript(items = listOf(UserItem("u:7", "Hello"), StepItem("t:70", StepKind.Tool, "bash", status = StepStatus.Done)))); settle()
        rule.onNodeWithText("Steps").assertDoesNotExist()
    }

    private fun many(n: Int) = Row.Working("working:t:1", (1..n).map { s(it, "bash", """{"command":"echo row $it"}""", status = if (it == n) StepStatus.Running else StepStatus.Done) }, WorkState.Live)

    @Test fun `it follows the work until the person scrolls`() {
        var work by mutableStateOf(many(30)); val open = StepsOpen(work)
        show { StepsContent(open, work, 0L) }; settle()
        rule.onNodeWithText("echo row 30").assertIsDisplayed()
        work = many(36); settle(); rule.onNodeWithText("echo row 36").assertIsDisplayed()
        rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(startY = 300f, endY = 1500f) }; settle()
        work = many(60); settle(); rule.onNodeWithText("echo row 60").assertDoesNotExist()
        rule.onNode(hasText("echo row 60")).assertDoesNotExist()
    }

    @Test fun `opening a step keeps the place while more come`() {
        var work by mutableStateOf(many(30)); val open = StepsOpen(work)
        show { StepsContent(open, work, 0L) }; settle()
        rule.onNodeWithText("echo row 28").performClick(); settle(); work = many(60); settle()
        rule.onNodeWithText("echo row 60").assertDoesNotExist()
    }

    @Test fun `each tap on the count goes to the next failure, and around`() {
        val work = Row.Working("w", (1..60).map { s(it, "bash", """{"command":"echo row $it"}""", "out $it", if (it in setOf(5, 30, 55)) StepStatus.Failed else StepStatus.Done) }); val open = StepsOpen(work)
        show { StepsContent(open, work, 0L) }; settle()
        for (n in listOf(5, 30, 55, 5)) { rule.onNodeWithText("3 failed").performClick(); settle(); rule.onNodeWithText("out $n").assertIsDisplayed() }
    }

    @Test fun `a long diff starts short and Copy has all of it`() {
        val old = (1..160).joinToString("\\n") { "row $it: beans" }; val new = (1..160).joinToString("\\n") { "row $it: peas" }
        val work = Row.Working("w", listOf(s(1, "read", """{"path":"src/rows.txt"}"""), s(2, "edit", """{"path":"src/rows.txt","oldText":"$old","newText":"$new"}""", "Edited src/rows.txt")))
        val open = StepsOpen(work, "t:2", unfold = true)
        show { StepsContent(open, work, 0L) }; settle()
        shoot("long-diff", screen = false)
        rule.onNodeWithContentDescription("Copy change").performClick(); assertEquals(320, copied!!.lines().size)
        rule.onNode(hasScrollToIndexAction()).performTouchInput { repeat(12) { down(androidx.compose.ui.geometry.Offset(300f, 1800f)); moveTo(androidx.compose.ui.geometry.Offset(300f, 200f)); up() } }; settle()
        shoot("long-diff-end", screen = false)
        rule.onNodeWithText("Show all").assertHeightIsAtLeast(48.dp).performClick(); settle(); rule.onNodeWithText("Show all").assertDoesNotExist()
    }
}
