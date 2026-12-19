package dev.dickey.hearth.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Auto-scroll: send lands at the bottom, streaming follows only while pinned, "Jump to latest" appears when scrolled up. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class ChatScrollTest {
    @get:Rule val rule = createComposeRule()

    private val old = (1..30).flatMap { listOf(UserItem("u:${1764600000000 + it * 2}", "question $it"), AssistantItem("a:${1764600000000 + it * 2 + 1}:0", "answer $it")) }
    private var items by mutableStateOf<List<dev.dickey.hearth.feature.chat.ChatItem>>(old)

    private fun show() = rule.setContent {
        HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
            Box(Modifier.size(390.dp, 844.dp)) { ChatContent(null, ChatState(attached = true, transcript = Transcript(items = items)), 0L, ComposerState(), ChatActions()) }
        }
    }

    @Test fun `opens at the bottom`() {
        show(); rule.waitForIdle()
        rule.onNodeWithText("answer 30").assertIsDisplayed()
    }

    @Test fun `sending lands at the bottom even after scrolling up`() {
        show(); rule.waitForIdle()
        rule.onRoot().performTouchInput { repeat(6) { swipeDown() } }
        rule.waitForIdle()
        items = items + UserItem("u:local:1", "my new message")
        rule.waitForIdle()
        rule.onNodeWithText("my new message").assertIsDisplayed()
    }

    @Test fun `a streaming reply is followed while at the bottom`() {
        show(); rule.waitForIdle()
        items = items + UserItem("u:local:1", "go") + AssistantItem("a:x:0", "line one\n\n" + "more words ".repeat(200), streaming = true)
        rule.waitForIdle()
        items = items.dropLast(1) + AssistantItem("a:x:0", "line one\n\n" + "more words ".repeat(200) + "\n\nTHE END", streaming = false)  // the stream ended: the rest flows out
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(4000); rule.waitForIdle()
        rule.onNodeWithText("THE END", substring = true).assertIsDisplayed()
    }

    @Test fun `scrolled up, a streaming reply does not yank the list and Jump to latest shows`() {
        show(); rule.waitForIdle()
        rule.onRoot().performTouchInput { repeat(6) { swipeDown() } }
        rule.waitForIdle()
        items = items + AssistantItem("a:y:0", "fresh reply that arrived", streaming = true)
        rule.waitForIdle()
        rule.onNodeWithText("Jump to latest").assertIsDisplayed()
        rule.onNodeWithText("Jump to latest").performClickCompat()
        rule.waitForIdle()
        rule.onNodeWithText("fresh reply that arrived", substring = true).assertIsDisplayed()
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.performClickCompat() = performClick()
}
