package dev.dickey.hearth.picks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.SideContent
import dev.dickey.hearth.feature.chat.SideLogic
import dev.dickey.hearth.feature.chat.SideUi
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.model.SideQuestion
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

/** Asking on the side: the + menu, the page to ask, the answer. Both themes. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class SideScreenTest {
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
    private val did = mutableListOf<String>()
    private val done = SideQuestion("q1", "c1", "How deep should the soil be?", "done", "**A foot** is enough for beans.\n\n```choices\n- Draw it\n- List them\n```", at = 2)
    private var side by mutableStateOf<SideQuestion?>(null)
    private var ui by mutableStateOf(SideUi(open = true))
    private fun chat(on: Boolean = true) = show {
        ChatContent(null, ChatState(attached = true, transcript = Transcript(items = listOf(UserItem("u:2", "How many plants fit in a bed?"), AssistantItem("a:2", "Twelve, a foot apart.")))), 0L, composer,
            ChatActions(header = ChatHeaderUi(id = "c1", title = "Beds"), modelName = "Opus", onSide = if (on) ({ did += "side" }) else null, side = side, onShowSide = { did += "show $it" }, onAttach = { did += "photo" }))
    }
    private fun sheet() = show { SideContent(ui, ReplyEnv(send = { did += "send $it" }), { ui = ui.copy(text = it) }, { did += "ask" }, { did += "show $it" }, { did += "discard $it" }, { did += "chat $it" }) }

    @Test fun `in the + menu, and only where it can be done`() {
        chat(); rule.onNodeWithContentDescription("Add").performClick(); rule.waitForIdle(); shoot("side-menu", screen = true)
        rule.onNodeWithText(SideLogic.ASK).performClick(); assertEquals(listOf("side"), did)
    }
    @Test fun `where it cannot be done the + adds a photo as before`() { chat(on = false); rule.onNodeWithContentDescription("Add photo").performClick(); assertEquals(listOf("photo"), did) }
    @Test fun `a line above the box says that the answer is there, and opens it`() {
        chat(); side = done.copy(status = "running"); rule.onNodeWithText("Answering on the side\u2026").assertExists()
        side = done; shoot("side-line"); rule.onNodeWithText("Answered on the side").assertHeightIsAtLeast(48.dp).performClick(); assertEquals(listOf("show q1"), did)
    }
    @Test fun `the page to ask, with the earlier ones`() {
        ui = SideUi(true, "How deep should the soil be?", listOf(done.copy(id = "q3", question = "And the paths?", status = "running"), done.copy(id = "q2", question = "Which beans climb?")))
        sheet(); rule.onNodeWithText(SideLogic.APART).assertExists(); shoot("side-ask")
        rule.onNodeWithText("Ask").performClick(); rule.onNodeWithText("Which beans climb?").performClick(); assertEquals(listOf("ask", "show q2"), did)
        ui = ui.copy(text = " "); rule.onNodeWithText("Ask").assertIsNotEnabled()
    }
    @Test fun `an answer - discard it or make it a chat, and nothing in it is sent`() {
        ui = SideUi(true, list = listOf(done), shown = "q1"); sheet(); shoot("side-answer")
        rule.onNodeWithText("Draw it").performClick(); assertTrue(did.toString(), did.isEmpty())
        rule.onNodeWithText(SideLogic.DISCARD).performClick(); rule.onNodeWithText(SideLogic.CHAT).performClick(); assertEquals(listOf("discard q1", "chat q1"), did)
        ui = ui.copy(list = listOf(done.copy(becameChat = "n1"))); rule.onNodeWithText(SideLogic.OPEN).assertExists()
        ui = ui.copy(list = listOf(done.copy(status = "failed", answer = "", error = "The model was too busy."))); rule.onNodeWithText("The model was too busy.").assertExists(); rule.onNodeWithText(SideLogic.CHAT).assertDoesNotExist(); rule.onNodeWithText(SideLogic.DISCARD).assertExists()
    }
}
