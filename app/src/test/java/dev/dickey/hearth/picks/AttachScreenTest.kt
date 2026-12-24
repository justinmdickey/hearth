package dev.dickey.hearth.picks

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.profiles.ProfileItem
import dev.dickey.hearth.feature.share.ShareContent
import dev.dickey.hearth.feature.share.Shared
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.model.BoxFile
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.SentFile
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

/** The + menu, the files in the message box and on a message, and the page a share opens. Both themes. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class AttachScreenTest {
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
    private val plan = SentFile("att_1", "Fence plan, second version.pdf", 1_240_000, "application/pdf")
    private val talk = Transcript(items = listOf(UserItem("u:1", "Which boards do I need?", listOf(ImageData.of(plan))), AssistantItem("a:1", "Twelve of the 6 ft cedar boards, and four posts.")))
    private fun chat(more: Boolean = true) = show {
        ChatContent(null, ChatState(attached = true, transcript = talk), 0L, composer, ChatActions(
            header = ChatHeaderUi(id = "c1", title = "Fence"), modelName = "Opus", onText = { composer = composer.copy(text = it) }, onAttach = { did += "photo" }, onRemoveFile = { did += "remove $it" }, onRetryFile = { did += "again $it" },
            onFile = if (more) ({ did += "file" }) else null, onConnectors = if (more) ({ did += "connectors" }) else null,
        ))
    }

    @Test fun `the menu - what can be added, with the words and the keyboard left alone`() {
        chat()
        rule.onNode(hasSetTextAction()).performClick(); rule.onNode(hasSetTextAction()).performTextInput("Half a sent"); rule.waitForIdle()
        rule.onNodeWithContentDescription("Add").performClick(); rule.waitForIdle()
        for (l in listOf("Photo", "File", "Connectors")) rule.onNode(hasText(l) and hasClickAction()).assertHeightIsAtLeast(48.dp)
        assertEquals("no camera in this app", 0, rule.onAllNodesWithText("Camera").fetchSemanticsNodes().size)
        rule.onNode(hasSetTextAction()).assertIsFocused(); shoot("add-menu", screen = true)
        rule.onNode(hasText("File") and hasClickAction()).performClick(); rule.waitForIdle()
        assertEquals(listOf("file"), did); assertEquals("closed", 0, rule.onAllNodesWithText("Connectors").fetchSemanticsNodes().size)
        rule.onNode(hasSetTextAction()).assertIsFocused(); assertEquals("Half a sent", composer.text)
    }

    @Test fun `with only photos to add it opens them at once`() {
        chat(more = false)
        rule.onNodeWithContentDescription("Add photo").performClick(); assertEquals(listOf("photo"), did)
    }

    @Test fun `in the box - on its way, there, and not taken`() {
        composer = composer.copy(text = "Please compare these", files = listOf(
            BoxFile("up-1", "Fence plan, second version.pdf", 1_240_000, "application/pdf", "work", plan, 1_240_000, true),
            BoxFile("up-2", "Price list.xlsx", 4_000_000, "", "work", plan, 1_000_000), BoxFile("up-3", "Site photos.zip", 30_000_000, "", "work", problem = dev.dickey.hearth.data.FileLogic.STOPPED, again = true)))
        chat()
        rule.onNodeWithText("25%", substring = true).assertExists()
        rule.onNodeWithText("Try again").assertHeightIsAtLeast(48.dp).performClick(); rule.onNodeWithContentDescription("Remove Price list.xlsx").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("again up-3", "remove up-2"), did); shoot("files-box")
    }

    @Test fun `on a message - its name and size`() {
        chat(); rule.onNodeWithText(plan.name).assertExists(); shoot("files-message")
    }

    @Test fun `share - the profile, a new chat or a recent one`() {
        val chats = listOf("Fence" to "c1", "Garden path" to "c2").map { (t, id) -> ChatSummary(id = id, title = t) }
        show {
            dev.dickey.hearth.feature.shell.OnSheet { sheet -> Box(Modifier.fillMaxWidth().background(sheet)) {
                ShareContent(Shared("", listOf(Uri.parse("content://com.example.files/a"), Uri.parse("content://com.example.files/b"))), listOf(ProfileItem("personal", "Personal", Hearth.colors.accent, 3), ProfileItem("work", "Work", Hearth.colors.success, 2)), "work", chats, null, { did += "profile $it" }, { did += "pick $it" })
            } }
        }
        rule.onNodeWithText("2 files").assertExists(); rule.onNodeWithText("Work").assertIsSelected()
        rule.onNodeWithText("Personal").assertHeightIsAtLeast(48.dp).performClick(); rule.onNodeWithText("New chat").performClick(); rule.onNodeWithText("Garden path").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("profile personal", "pick null", "pick c2"), did); assertTrue(rule.onAllNodesWithText("Send").fetchSemanticsNodes().isEmpty()); shoot("share")
    }
}
