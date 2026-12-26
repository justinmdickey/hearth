package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.MarkdownText
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.reply.BlockStore
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.reply.MemoryBlockStore
import dev.dickey.hearth.reply.MsgCtx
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

/** The parts of a reply that are changed and sent back, on a narrow phone: what a tap does, what is sent, what is there again later. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1600dp-xhdpi")
class UiActScreensTest {
    @get:Rule val rule = createComposeRule()

    @org.junit.Before fun fresh() { dev.dickey.hearth.feature.chat.UiGuard.resetForTest(androidx.test.core.app.ApplicationProvider.getApplicationContext()) }

    private fun reply(name: String) = javaClass.classLoader!!.getResource("fixtures/ui-act/$name.md")!!.readText()

    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var large by mutableStateOf(false)
    private var streaming by mutableStateOf(false)
    private var env by mutableStateOf(ReplyEnv())
    /** Everything the person sent after the reply; the reply reads its answers from here, as in the app. */
    private val sent = mutableStateListOf<String>()

    private fun fresh(kept: BlockStore = MemoryBlockStore()) = ReplyEnv(send = { sent += it }, userAfter = { sent.toList() }, blocks = kept)
    private fun show(name: String, kept: BlockStore = MemoryBlockStore()) {
        env = fresh(kept); val text = reply(name)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                val d = LocalDensity.current
                androidx.compose.runtime.key(env) {
                    CompositionLocalProvider(LocalReplyEnv provides env, LocalMsg provides MsgCtx("k1", "e1", streaming), LocalDensity provides Density(d.density, if (large) 1.6f else 1f)) {
                        Column(Modifier.testTag("shot").width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(text, false) }
                    }
                }
            }
        }
        rule.waitForIdle()
    }
    /** The app was closed and opened again: nothing is left but what was written down. */
    private fun restart(kept: BlockStore) { env = fresh(kept); rule.waitForIdle() }
    private fun tap(t: String) { rule.onAllNodesWithText(t)[0].performClick(); rule.waitForIdle() }
    private fun has(t: String) = assertTrue("\"$t\" is not on the screen", rule.onAllNodesWithText(t, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
    private fun hasNot(t: String) = assertEquals("\"$t\" is on the screen", 0, rule.onAllNodesWithText(t, useUnmergedTree = true).fetchSemanticsNodes().size)
    private fun top(t: String) = rule.onNodeWithText(t, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
    private fun tall() = rule.onNodeWithTag("shot").fetchSemanticsNode().size.height
    /** The words of what was sent, without the line of JSON the chat hides. */
    private fun words() = sent.last().substringBefore("\n\n```json")
    private fun picture(name: String) = rule.onNodeWithTag("shot").captureRoboImage("build/ui-act/$name.png", RoborazziOptions())

    // ---- an order ----

    @Test fun `a line is pulled to another place by its handle`() {
        show("order")
        val handles = rule.onAllNodesWithContentDescription("Drag to move", useUnmergedTree = true)
        val far = top("Swim at the lake") - top("Farmers market")
        handles[0].performTouchInput { down(center); repeat(20) { moveBy(Offset(0f, far * 1.1f / 20)) } }
        rule.waitForIdle(); picture("order-dragging")
        handles[0].performTouchInput { up() }; rule.waitForIdle()
        assertTrue(top("Farmers market") > top("Swim at the lake")); assertTrue(top("Farmers market") < top("Cook dinner"))
        assertEquals("nothing goes out without a tap", 0, sent.size)
        tap("Send order")
        assertEquals("Order of Saturday:\n1. Fix the back gate\n2. Lunch with Sam\n3. Swim at the lake\n4. Farmers market\n5. Cook dinner", words())
        has("Sent"); hasNot("Send order")
        assertTrue("it stays as it was sent", top("Farmers market") > top("Swim at the lake"))
    }

    @Test fun `buttons and a screen reader move a line as well`() {
        show("order"); tap("Cook dinner"); tap("Move up"); tap("Move up")
        assertTrue(top("Cook dinner") < top("Lunch with Sam"))
        val line = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions) and androidx.compose.ui.test.hasText("Fix the back gate")).fetchSemanticsNode()
        val actions = line.config[SemanticsActions.CustomActions]
        assertEquals(listOf("Move up", "Move down"), actions.map { it.label })
        rule.runOnIdle { actions.first().action() }; rule.waitForIdle()
        assertTrue(top("Fix the back gate") < top("Farmers market"))
        tap("Reset"); assertTrue(top("Fix the back gate") > top("Farmers market")); hasNot("Reset")
    }

    // ---- changes ----

    @Test fun `a packing list is changed, and it is still so after a restart, before and after it is sent`() {
        val kept = MemoryBlockStore(); show("packing", kept)
        rule.onNodeWithText("Send changes").assertIsNotEnabled()
        tap("Rain jacket"); tap("Remove"); has("Removed Rain jacket"); tap("Undo"); has("Rain jacket"); hasNot("Undo")
        tap("Rain jacket"); tap("Remove")
        tap("Headlamp"); rule.onNodeWithContentDescription("Line 4").performTextReplacement("Two headlamps"); rule.waitForIdle()
        rule.onNodeWithContentDescription("Add a line").performTextInput("Bear spray"); rule.onNodeWithContentDescription("Add a line").performImeAction(); rule.waitForIdle()
        restart(kept); has("Bear spray"); has("Two headlamps"); hasNot("Rain jacket"); assertEquals(0, sent.size)
        rule.onNodeWithText("Send changes").assertIsEnabled(); tap("Send changes")
        assertEquals("Changes to Packing list:\n- Headlamp → Two headlamps\n- Removed: Rain jacket\n- Added: Bear spray", words())
        // Another device: nothing was kept there, only the chat is the same.
        restart(MemoryBlockStore()); has("Sent"); has("Bear spray"); has("Two headlamps"); hasNot("Rain jacket"); hasNot("Send changes")
    }

    @Test fun `a figure in a table is typed over, and the sum follows`() {
        show("budget"); has("$2,310")
        rule.onNodeWithContentDescription("Eating out, Plan").performTextReplacement("260"); rule.waitForIdle()
        has("$2,370"); has("$2,532"); assertEquals(0, sent.size)
        tap("Send changes")   // straight from the field: the last letter counts
        assertEquals("Changes to Monthly budget:\n- Eating out, Plan: $200 → $260\n- Total, Plan: $2,370", words())
        has("$260"); has("$2,370"); has("Sent")
    }

    @Test fun `an emptied field is what it was`() {
        show("details")
        rule.onNodeWithContentDescription("Guests").performTextReplacement("6"); rule.waitForIdle(); has("Reset")
        rule.onNodeWithContentDescription("Guests").performTextReplacement(""); rule.waitForIdle(); hasNot("Reset")
        rule.onNodeWithText("Send changes").assertIsNotEnabled()
    }

    @Test fun `a line that was typed and not added yet goes along with Send`() {
        show("packing"); rule.onNodeWithContentDescription("Add a line").performTextInput("Bear spray"); rule.waitForIdle()
        rule.onNodeWithText("Send changes").assertIsEnabled(); tap("Send changes")
        assertEquals("Changes to Packing list:\n- Added: Bear spray", words()); has("Sent"); has("Bear spray")
    }

    @Test fun `Reset also empties the field the person is in`() {
        show("details"); val guests = rule.onNodeWithContentDescription("Guests")
        val was = guests.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        guests.performClick(); guests.performTextReplacement("6"); rule.waitForIdle(); tap("Reset")
        assertEquals(was, rule.onNodeWithContentDescription("Guests").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    @Test fun `an answer that waits for the run to end is not sent twice`() {
        var chat by mutableStateOf(Transcript(running = true, items = listOf(UserItem("u:1", "Plan it"), AssistantItem("a:1", reply("order"), stop = "stop"), UserItem("u:2", "And the weather?"))))
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) {
            ChatContent(null, ChatState(attached = true, transcript = chat), 0L, ComposerState(), ChatActions(), ReplyEnv(send = { sent += it; chat = chat.withWaiting(sent.size, it, emptyList()) }))
        } }
        rule.waitForIdle(); tap("Send order"); assertEquals(1, sent.size)
        assertEquals("it can be sent again", 0, rule.onAllNodesWithText("Send order").fetchSemanticsNodes().size)
    }

    @Test fun `nothing can be changed while the reply is still being written, and nothing jumps when it is done`() {
        streaming = true; show("order"); val before = tall()
        rule.onNodeWithText("Send order").assertIsNotEnabled()
        streaming = false; rule.waitForIdle()
        assertEquals(before, tall()); rule.onNodeWithText("Send order").assertIsEnabled()
        tap("Send order"); assertEquals(before, tall())
    }

    // ---- questions and values ----

    @Test fun `several questions are answered together`() {
        val kept = MemoryBlockStore(); show("questions", kept)
        rule.onNodeWithText("Send").assertIsNotEnabled()
        tap("September"); tap("Campsite"); tap("Cabin by the lake"); tap("Hiking"); tap("Swimming")
        assertEquals("a tap only picks", 0, sent.size); has("3 of 3 answered")
        restart(kept); has("3 of 3 answered"); tap("Send")
        assertEquals("Trip:\n- When do you want to go? September\n- Where do you want to stay? Cabin by the lake\n- What do you want to do? Hiking, Swimming", words())
        restart(MemoryBlockStore()); has("Sent"); assertEquals(4, rule.onAllNodesWithText("✓", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test fun `an answer an older app sent to one of several questions still shows`() {
        sent += dev.dickey.hearth.feature.chat.Ui18.choiceAnswer("e1:0/stay", listOf("Hotel in town", "Cabin by the lake", "Campsite"), setOf(2))
        show("questions"); has("Sent"); assertEquals(1, rule.onAllNodesWithText("✓", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test fun `a button says and sends the values as they are now`() {
        val kept = MemoryBlockStore(); show("tune", kept); has("Plan 8 km")
        rule.onNodeWithContentDescription("Distance").performSemanticsAction(SemanticsActions.SetProgress) { it(12f) }; rule.waitForIdle()
        tap("Steady"); tap("Hills"); has("Plan 12 km")
        restart(kept); has("Plan 12 km"); assertEquals(0, sent.size); tap("Plan 12 km")
        assertEquals("Plan a run of 12 km at a pace that is Steady, hills: yes", words())
        restart(MemoryBlockStore()); has("Plan 12 km")
        rule.onNodeWithText("Steady").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
    }

    // ---- charts and tables ----

    @Test fun `a tapped point says every value, and a series is hidden by its name`() {
        show("chart"); val before = tall()
        rule.onNode(SemanticsMatcher("the plot") { n -> n.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("Line chart") } == true }).performTouchInput { click(Offset(width * 0.6f, height / 2f)) }
        rule.waitForIdle(); has("$151"); has("$97"); has("$52"); assertEquals("nothing moves", before, tall())
        tap("Groceries"); hasNot("$151"); has("$97")
        tap("Eating out"); tap("Transport"); has("$151"); has("$52")   // the last one brings all back
    }

    @Test fun `a long table is filtered and sorted`() {
        show("cities"); has("14 rows")
        rule.onNodeWithContentDescription("Filter the table").performTextReplacement("jap"); rule.waitForIdle()
        has("2 of 14"); has("Kyoto"); hasNot("Lima")
        rule.onNodeWithContentDescription("Filter the table").performTextReplacement("coast it"); rule.waitForIdle(); has("Genoa"); hasNot("Turin")
        rule.onNodeWithContentDescription("Filter the table").performTextReplacement("zzz"); rule.waitForIdle(); has("No row has that")
        rule.onNodeWithContentDescription("Clear the filter").performClick(); rule.waitForIdle(); has("14 rows"); has("Lima")
    }

    // ---- pictures ----

    private fun pictures(name: String, before: () -> Unit = {}) {
        show(name); before()
        for ((suffix, t, big) in listOf(Triple("dark", ThemeChoice.Dark, false), Triple("light", ThemeChoice.Light, false), Triple("large", ThemeChoice.Dark, true))) { theme = t; large = big; rule.waitForIdle(); picture("$name-$suffix") }
    }
    private fun point() { rule.onNode(SemanticsMatcher("the plot") { n -> n.config.getOrNull(SemanticsProperties.ContentDescription)?.any { "chart" in it } == true }).performTouchInput { click(Offset(width * 0.6f, height / 2f)) }; rule.waitForIdle() }
    @Test fun `pictures of an order`() = pictures("order") { tap("Lunch with Sam"); tap("Move up") }
    @Test fun `pictures of a packing list`() = pictures("packing") { tap("Rain jacket"); tap("Remove"); tap("Headlamp"); rule.onNodeWithContentDescription("Line 4").performTextReplacement("Two headlamps") }
    @Test fun `pictures of a budget`() = pictures("budget") { rule.onNodeWithContentDescription("Eating out, Plan").performTextReplacement("260") }
    @Test fun `pictures of the details of a booking`() = pictures("details") { rule.onNodeWithContentDescription("Guests").performTextReplacement("6") }
    @Test fun `pictures of a budget that was sent`() = run { show("budget"); rule.onNodeWithContentDescription("Eating out, Plan").performTextReplacement("260"); tap("Send changes"); picture("budget-sent") }
    @Test fun `pictures of questions`() = pictures("questions") { tap("September"); tap("Hiking"); tap("Swimming") }
    @Test fun `pictures of values and a button`() = pictures("tune") { tap("Steady") }
    @Test fun `pictures of a line chart`() = pictures("chart") { point(); tap("Transport") }
    @Test fun `pictures of a bar chart`() = pictures("bars") { point() }
    @Test fun `pictures of a filtered table`() = pictures("cities") { rule.onNodeWithContentDescription("Filter the table").performTextReplacement("coast") }
}
