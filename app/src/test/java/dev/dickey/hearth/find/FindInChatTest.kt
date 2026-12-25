package dev.dickey.hearth.find

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatItem
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.FindLogic
import dev.dickey.hearth.feature.chat.FindUi
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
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

/** Find in chat on the real chat screen: the way from match to match, what it says, and that it leaves the chat alone. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class FindInChatTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val plan = "Here is the plan for the beds.\n\n| Bed | Crop | Water |\n|---|---|---|\n| North | Garlic | Weekly |\n| South | Beans | Daily |\n\n" +
        "Put the *garlic* in before the first frost.\n\n```details The tools\nA garlic planter and a rake.\n```\n\n```chart bar\nunit: kg\n| Crop | Harvest |\n|---|---|\n| Garlic | 4 |\n| Beans | 7 |\n```\n\nThat is all."
    private val talk: List<ChatItem> = (1..20).flatMap { listOf<ChatItem>(UserItem("u:$it", if (it == 3) "Is GÄRLIC easy to grow?" else "question $it"), AssistantItem("a:$it:0", if (it == 18) plan else "answer $it")) }
    private var items by mutableStateOf(talk)
    private var open by mutableStateOf(true)
    private var older by mutableStateOf(FindLogic.Older.Done)
    private var looked = 0

    private fun show(theme: ThemeChoice = ThemeChoice.Dark, scale: Float = 1f, start: String = "") = rule.setContent {
        HearthTheme(theme, AccentChoice.Gold) {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                Box(Modifier.size(390.dp, 844.dp).background(Hearth.colors.background)) {
                    ChatContent(null, ChatState(attached = true, transcript = Transcript(items = items)), 0L, ComposerState(), ChatActions(
                        header = ChatHeaderUi(id = "c", title = "The garden"), find = if (open) FindUi(older, { looked++ }, { open = false }, start) else null))
                }
            }
        }
    }
    private fun says(text: String) = rule.waitUntil("says $text", 10_000) { rule.waitForIdle(); runCatching { rule.onNodeWithText(text).assertExists() }.isSuccess }
    private fun type(text: String) = rule.onNodeWithContentDescription("Find in chat").performTextReplacement(text)
    private fun up() = rule.onNodeWithContentDescription("Older match").performClick()
    private fun settle() { repeat(12) { rule.mainClock.advanceTimeBy(100); rule.waitForIdle() } }

    @Test fun `it starts at the newest match, goes up through folds, and around`() {
        show(); type("garlic"); says("1 of 5"); settle()
        assertEquals(1, looked)
        rule.onNodeWithText("Jump to latest").assertIsDisplayed()
        up(); says("2 of 5"); settle()
        rule.onNodeWithText("A garlic planter and a rake.").assertIsDisplayed()   // the fold it is in opened
        up(); says("3 of 5"); settle()
        rule.onNodeWithText("Put the garlic in before the first frost.").assertIsDisplayed()
        up(); says("4 of 5"); settle(); rule.onAllNodesWithText("Garlic").onFirst().assertIsDisplayed()
        up(); says("5 of 5"); settle()
        val at = rule.onNodeWithText("Is GÄRLIC easy to grow?").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("under the bar: $at", at.top > 80.dp)
        up(); says("1 of 5")
        rule.onNodeWithContentDescription("Newer match").performClick(); says("5 of 5")
    }

    @Test fun `No matches is not said before everything was looked at`() {
        older = FindLogic.Older.Searching
        show(); type("walnut"); says(FindLogic.SEARCHING)
        items = listOf<ChatItem>(UserItem("u:0", "Where does the walnut go?")) + items; says("1 of 1 · " + FindLogic.SEARCHING)
        older = FindLogic.Older.Done; says("1 of 1")
        type("chestnut"); says(FindLogic.NONE)
        older = FindLogic.Older.Failed; says(FindLogic.FAILED)
    }

    @Test fun `an answer that is being written does not move the match, and closing leaves it there`() {
        show(); type("QUESTION 9"); says("1 of 1"); settle()
        val at = rule.onNodeWithText("question 9").assertIsDisplayed().getUnclippedBoundsInRoot()
        (1..5).forEach { n -> items = talk + AssistantItem("a:live:0", "more words ".repeat(60 * n), streaming = true); settle() }
        assertEquals(at, rule.onNodeWithText("question 9").getUnclippedBoundsInRoot())
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; settle()
        assertFalse(open)
        rule.onNodeWithText("The garden").assertIsDisplayed()
        rule.onNodeWithText("question 9").assertIsDisplayed()
    }

    @Test fun `without a match the chat follows its answer as always`() {
        show(); rule.onNodeWithContentDescription("Find in chat").performTextInput("zebra"); says(FindLogic.NONE)
        items = talk + AssistantItem("a:21:0", "a long one\n\n" + "words ".repeat(400) + "\n\nTHE END"); settle()
        rule.onNodeWithText("THE END").assertIsDisplayed()
    }

    private fun picture(name: String, theme: ThemeChoice, scale: Float, query: String, ups: Int, count: String) {
        show(theme, scale, query); says("1 of $count"); settle()
        repeat(ups) { n -> up(); says("${n + 2} of $count"); settle() }
        rule.onRoot().captureRoboImage("../docs/screenshots/find-in-chat/$name.png")
    }
    @Test fun `picture words dark`() = picture("words-dark", ThemeChoice.Dark, 1f, "garlic", 2, "5")
    @Test fun `picture cell light`() = picture("cell-light", ThemeChoice.Light, 1f, "garlic", 3, "5")
    @Test fun `picture chart light`() = picture("chart-light", ThemeChoice.Light, 1f, "garlic", 0, "5")
    @Test fun `picture large dark`() = picture("large-dark", ThemeChoice.Dark, 1.8f, "garlic", 2, "5")
    @Test fun `picture large light`() { older = FindLogic.Older.Searching; picture("large-light", ThemeChoice.Light, 1.8f, "garlic", 3, "5 · " + FindLogic.SEARCHING) }
}
