package dev.dickey.hearth.picks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.dickey.hearth.feature.chat.AgainHost
import dev.dickey.hearth.feature.chat.AgainLogic
import dev.dickey.hearth.feature.chat.AgainUi
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChangeContent
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.Rewind
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.chat.VersionsContent
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.model.AgainAsk
import dev.dickey.hearth.model.ChatCan
import dev.dickey.hearth.reply.ReplyEnv
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Long press on one's own message, the page to change it, and the older versions. Both themes. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class AgainScreenTest {
    @get:Rule val rule = createComposeRule()
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var composer by mutableStateOf(ComposerState(dictationAvailable = true))
    private fun show(content: @Composable () -> Unit) = rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
    private fun shoot(name: String, screen: Boolean = false) {
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) {
            theme = t; rule.waitForIdle(); val f = "../docs/screenshots/picks/$name-$n.png"
            if (screen) captureScreenRoboImage(f) else rule.onRoot().captureRoboImage(f, RoborazziOptions())
        }
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }
    private val old = listOf(UserItem("u:1", "How many plants fit in a bed three feet wide?", entryId = "m1"), AssistantItem("a:1", "Nine, a foot apart.\n\n```choices\n- Draw it\n- List them\n```", stop = "stop"))
    private val talk = Transcript(items = listOf(UserItem("u:2", "How many plants fit in a bed four feet wide?", entryId = "m2", version = 2, before = "M"), AssistantItem("a:2", "Twelve, a foot apart.")), rewinds = mapOf("M" to Rewind(old, 0)))
    private val did = mutableListOf<String>()
    private fun chat(can: ChatCan? = ChatCan(again = ChatCan.Can(true)), feature: Boolean = true) = show {
        ChatContent(null, ChatState(attached = true, transcript = talk), 0L, composer, ChatActions(
            header = ChatHeaderUi(id = "c1", title = "Beds"), modelName = "Opus", can = can, onAgain = if (feature) ({ m, change -> did += "${m.entryId} $change" }) else null, onSendText = { did += "send $it" }))
    }
    private fun press() { rule.onNodeWithText("four feet wide", substring = true).performTouchInput { longClick() }; rule.waitForIdle() }

    @Test fun `long press - change it or try again`() {
        chat(); press(); shoot("again-menu", screen = true)
        rule.onNodeWithText(AgainLogic.CHANGE).performClick(); press(); rule.onNodeWithText(AgainLogic.RETRY).performClick()
        assertEquals(listOf("m2 true", "m2 false"), did)
    }
    @Test fun `where it does not work only Copy is there`() {
        chat(can = ChatCan(again = ChatCan.Can(false))); press()
        rule.onNodeWithText("Copy").assertExists(); rule.onNodeWithText(AgainLogic.CHANGE).assertDoesNotExist(); rule.onNodeWithText(AgainLogic.RETRY).assertDoesNotExist()
    }
    @Test fun `2 of 2 opens the older version, and nothing in it can be sent`() {
        chat(); rule.onNodeWithText("2 of 2").assertHeightIsAtLeast(48.dp).performClick(); rule.waitForIdle()
        rule.onNodeWithText("Older version").assertExists(); rule.onNodeWithText("1 of 2").assertExists(); rule.onNodeWithText("three feet wide", substring = true).assertExists()
        shoot("again-versions", screen = true)
        rule.onNodeWithText("Draw it").performClick(); assertTrue(did.toString(), did.isEmpty())
    }
    @Test fun `three versions can be paged`() {
        show { VersionsContent(listOf(old, old.map { if (it is UserItem) it.copy(text = "Second try") else it }), 3) }
        rule.onNodeWithText("2 of 3").assertExists(); rule.onNodeWithContentDescription("Older").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("1 of 3").assertExists(); rule.onNodeWithText("three feet wide", substring = true).assertExists()
        rule.onNodeWithContentDescription("Older").performClick(); rule.onNodeWithText("1 of 3").assertExists()
        rule.onNodeWithContentDescription("Newer").performClick(); rule.onNodeWithText("Second try").assertExists()
    }
    private var ui by mutableStateOf(AgainUi("m1", true, AgainAsk(true, null, "How wide?", true), "How wide?"))
    @Test fun `the page to change a message - what stays is said only where it matters`() {
        show { ChangeContent(ui, { ui = ui.copy(text = it) }, { did += "send" }, { did += "cancel" }) }
        rule.onNodeWithText(AgainLogic.STAYS).assertExists(); shoot("again-change")
        rule.onNodeWithText(AgainLogic.CHANGE_SEND).performClick(); rule.onNodeWithText("Cancel").performClick(); assertEquals(listOf("send", "cancel"), did)
        ui = ui.copy(text = " "); rule.onNodeWithText(AgainLogic.CHANGE_SEND).assertIsNotEnabled()
        ui = ui.copy(ask = ui.ask!!.copy(mayHaveChanged = false), text = "x", problem = AgainLogic.LOST)
        rule.onNodeWithText(AgainLogic.STAYS).assertDoesNotExist(); rule.onNodeWithText(AgainLogic.LOST).assertExists(); rule.onNodeWithText(AgainLogic.CHANGE_SEND).assertIsEnabled()
    }
    @Test fun `try again asks first where files may have changed`() {
        show { AgainHost(AgainUi("m1", false, AgainAsk(true, null, "x", true), "x"), {}, { did += "send" }, { did += "close" }, {}) }
        rule.onNodeWithText(AgainLogic.STAYS).assertExists(); shoot("again-try", screen = true)
        rule.onNodeWithText(AgainLogic.RETRY).performClick(); assertEquals(listOf("send"), did)
    }
    @Test fun `a link to a message opens what it stands in, and one that is not here is let go`() {
        var want by mutableStateOf<String?>("m1"); var done = 0
        val steps = Transcript(items = talk.items + UserItem("u:3", "And the paths?", entryId = "m3") + StepItem("t:1", StepKind.Read, "read", status = StepStatus.Done) + AssistantItem("a:3", "Checking the paths.", stop = "toolUse", entryId = "m4") + StepItem("t:2", StepKind.Read, "read", status = StepStatus.Done) + AssistantItem("a:4", "Gravel.", stop = "stop", entryId = "m5"), rewinds = talk.rewinds)
        show { ChatContent(null, ChatState(attached = true, transcript = steps), 0L, composer, ChatActions(header = ChatHeaderUi(id = "c1", title = "Beds")), ReplyEnv(focusEntry = want, focusDone = { want = null; done++ })) }
        rule.waitForIdle(); rule.onNodeWithText("Older version").assertExists(); rule.onNodeWithText("three feet wide", substring = true).assertExists(); assertEquals(1, done)
        rule.onNodeWithText("Checking the paths.").assertDoesNotExist(); want = "m4"; rule.waitForIdle(); rule.onNodeWithText("Steps").assertExists(); rule.onNodeWithText("Checking the paths.").assertExists(); assertEquals(2, done)
        want = "m9"; rule.waitForIdle(); assertEquals("nothing jumps later", 3, done)
    }
    @Test fun `none of the words says undo or restore`() = assertTrue(listOf(AgainLogic.CHANGE, AgainLogic.RETRY, AgainLogic.CHANGE_SEND, AgainLogic.STAYS, AgainLogic.LOST).none { Regex("undo|restore", RegexOption.IGNORE_CASE).containsMatchIn(it) })
}
