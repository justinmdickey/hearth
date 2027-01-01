package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.AssistantBlock
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.BlockView
import dev.dickey.hearth.feature.chat.MarkdownText
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.UserBubble
import dev.dickey.hearth.feature.chat.UserItem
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

/**
 * Links in chat can be tapped. Before 1.28.1 they were only coloured: nothing opened, in any reply. Each test puts a finger on the
 * link's own letters and checks what was opened. Invented addresses only.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class ChatLinksScreensTest {
    @get:Rule val rule = createComposeRule()

    private val opened = ArrayList<String>()
    private var copied: String? = null
    private val uri = object : UriHandler { override fun openUri(uri: String) { opened += uri } }
    private val clip = object : ClipboardManager {
        override fun setText(annotatedString: AnnotatedString) { copied = annotatedString.text }
        override fun getText(): AnnotatedString? = copied?.let { AnnotatedString(it) }
    }
    private var theme by mutableStateOf(ThemeChoice.Dark)

    private fun show(height: Int = 700, content: @Composable () -> Unit) = rule.setContent {
        CompositionLocalProvider(LocalUriHandler provides uri, LocalClipboardManager provides clip) {
            HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(360.dp, height.dp).background(Hearth.colors.background).padding(16.dp)) { content() } }
        }
    }
    private fun reply(text: String, streaming: Boolean = false) = show { AssistantBlock(AssistantItem("a1", text, streaming = streaming), onRetry = {}) }

    /** The middle of the first letters of [what] inside the text node. */
    private fun SemanticsNodeInteraction.at(what: String): Offset {
        val node = fetchSemanticsNode()
        val out = ArrayList<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(out)
        val l = out.first()
        val i = l.layoutInput.text.text.indexOf(what)
        assertTrue("'$what' is in the text", i >= 0)
        return l.getBoundingBox(i + minOf(2, what.length - 1)).center
    }
    /** The text itself, not the message around it (which merges its children for TalkBack). */
    private fun textNode(t: String) = rule.onNodeWithText(t, substring = true, useUnmergedTree = true)
    private fun shownText(t: String): AnnotatedString = textNode(t).fetchSemanticsNode().config[SemanticsProperties.Text].first()
    private fun tap(nodeText: String, what: String) { val n = textNode(nodeText); val p = n.at(what); n.performTouchInput { click(p) }; rule.waitForIdle() }
    private fun hold(nodeText: String, what: String) { val n = textNode(nodeText); val p = n.at(what); n.performTouchInput { longClick(p) }; rule.waitForIdle() }

    @Test fun `a Markdown link in a reply opens in the browser`() {
        reply("Read [the guide](https://example.com/guide) first.")
        tap("Read", "the guide")
        assertEquals(listOf("https://example.com/guide"), opened)
    }

    @Test fun `a link to an older chat opens in the app, never in the browser, and any other hearth address is only words`() {
        val chats = ArrayList<dev.dickey.hearth.feature.chat.ChatLink>()
        show { CompositionLocalProvider(dev.dickey.hearth.feature.chat.LocalOpenChat provides { chats += it }) { AssistantBlock(AssistantItem("a1", "Like in [Garden beds](hearth://chat/c%2F1/m1) and [this](hearth://delete/c1) one."), onRetry = {}) } }
        tap("Like in", "Garden beds"); tap("Like in", "this")
        assertEquals(listOf(dev.dickey.hearth.feature.chat.ChatLink("c/1", "m1")), chats); assertTrue(opened.toString(), opened.isEmpty())
        hold("Like in", "Garden beds"); rule.onNodeWithText("Copy link").assertDoesNotExist(); rule.onNodeWithText("Open chat").performClick(); assertEquals(2, chats.size)
    }

    @Test fun `bare, www and angle-bracket addresses open - without the sentence's punctuation`() {
        reply("One https://example.com/a.\n\nTwo www.example.com/b, yes.\n\nThree <https://example.com/c>!")
        tap("One", "https://example.com/a"); tap("Two", "www.example.com/b"); tap("Three", "https://example.com/c")
        assertEquals(listOf("https://example.com/a", "https://www.example.com/b", "https://example.com/c"), opened)
    }

    @Test fun `a tap beside the link opens nothing`() {
        reply("Read [the guide](https://example.com/guide) first, then carry on with the rest.")
        tap("Read", "carry on")
        assertTrue(opened.isEmpty())
    }

    @Test fun `links inside bold, a list, a heading, a quote, a callout and a table open`() {
        reply(
            "## Head [L1](https://example.com/h)\n\n**Bold [L2](https://example.com/b) text**\n\n- item [L3](https://example.com/i) here\n\n> quote [L4](https://example.com/q) here\n\n" +
                "> [!NOTE]\n> note [L5](https://example.com/n) here\n\n| Name | Where |\n|---|---|\n| Site | [L6](https://example.com/t) |",
        )
        for (n in 1..6) tap("L$n", "L$n")
        assertEquals(listOf("h", "b", "i", "q", "n", "t").map { "https://example.com/$it" }, opened)
    }

    @Test fun `a link in a rich ui block opens`() {
        reply("```ui\n{\"type\":\"card\",\"title\":\"Info\",\"children\":[{\"type\":\"text\",\"text\":\"Rich [link](https://example.com/ui) here\"}]}\n```")
        tap("Rich", "link")
        assertEquals(listOf("https://example.com/ui"), opened)
    }

    @Test fun `an address in inline code opens, the same address in a code block does not`() {
        reply("Call `https://example.com/api` now.\n\n```\nhttps://example.com/block\n```")
        tap("Call", "https://example.com/api")
        assertEquals(listOf("https://example.com/api"), opened)
        // The code block is only for copying: no text on screen links to its address.
        val texts = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text] }
        assertTrue(texts.any { "https://example.com/block" in it.text })
        assertEquals(listOf("https://example.com/api"), texts.flatMap { t -> t.getLinkAnnotations(0, t.length).map { (it.item as LinkAnnotation.Url).url } })
    }

    @Test fun `a link in the line that is still streaming opens`() {
        // The newest line of a streaming reply is drawn with the fade at its tail: the same text, the other code path.
        show { MarkdownText("Streaming [the guide](https://example.com/s) and more", streaming = true) }
        tap("Streaming", "the guide")
        assertEquals(listOf("https://example.com/s"), opened)
    }

    @Test fun `a reply that is still arriving - its link opens as soon as it is on screen`() {
        reply("Arriving [the guide](https://example.com/live) now", streaming = true)
        rule.waitUntil(15_000) { rule.onAllNodesWithText("the guide", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        tap("Arriving", "the guide")
        assertEquals(listOf("https://example.com/live"), opened)
    }

    @Test fun `a link in the person's own message opens, and its words are not turned into Markdown`() {
        show { UserBubble(UserItem("u1", "is **this** ok https://example.com/mine?")) }
        textNode("is **this** ok https://example.com/mine?").assertExists()
        tap("is **this**", "https://example.com/mine")
        assertEquals(listOf("https://example.com/mine"), opened)
    }

    @Test fun `long press on a link offers Copy link and does not open it`() {
        reply("Read [the guide](https://example.com/guide) first.")
        hold("Read", "the guide")
        rule.onNodeWithText("Copy link").assertExists()
        assertTrue("lifting the finger after a long press does not open the link", opened.isEmpty())
        rule.onAllNodesWithText("Retry").assertCountEquals(0)          // the link's menu, not the message's
        rule.onNodeWithText("Copy link").performClick()
        assertEquals("https://example.com/guide", copied)
        rule.onAllNodesWithText("Copy link").assertCountEquals(0)
    }

    @Test fun `long press beside a link still opens the message's own menu`() {
        reply("Read [the guide](https://example.com/guide) first, then carry on with the rest.")
        hold("Read", "carry on")
        rule.onNodeWithText("Read aloud").assertExists()
        rule.onAllNodesWithText("Copy link").assertCountEquals(0)
        rule.onNodeWithText("Copy").performClick()
        assertEquals("Read [the guide](https://example.com/guide) first, then carry on with the rest.", copied)
    }

    @Test fun `an address that must not open is plain text - a tap does nothing`() {
        reply("Tap [here](javascript:alert(1)) or [there](intent://example#Intent;end) please.")
        tap("Tap", "here"); tap("Tap", "there")
        assertTrue(opened.isEmpty())
        val text = shownText("Tap here or there please.")
        assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
    }

    @Test fun `TalkBack is told they are links, with the address they open`() {
        reply("Read [the guide](https://example.com/guide) or https://example.com/a.")
        val text = shownText("Read")
        val links = text.getLinkAnnotations(0, text.length)
        assertEquals(listOf("https://example.com/guide", "https://example.com/a"), links.map { (it.item as LinkAnnotation.Url).url })
        assertEquals("the guide", text.text.substring(links[0].start, links[0].end))
    }

    @Test fun `links look like links in both themes`() {
        show(420) {
            Column {
                UserBubble(UserItem("u1", "Is https://example.com/garden still right?"))
                AssistantBlock(AssistantItem("a1", "Yes: [the garden plan](https://example.com/garden), also www.example.com/beds and `https://example.com/api`.\n\n- [Watering](https://example.com/water)\n\n```\nhttps://example.com/in-a-code-block\n```"), onRetry = {})
            }
        }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.28.1/chat-links-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.28.1/chat-links-light.png", RoborazziOptions())
    }

    @Test fun `links in a ui block's notice, list row and plain list open`() {
        reply(
            "```ui\n{\"type\":\"stack\",\"children\":[" +
                "{\"type\":\"notice\",\"text\":\"Read [the note](https://example.com/n) first\"}," +
                "{\"type\":\"list\",\"items\":[{\"text\":\"Row [one](https://example.com/l)\",\"detail\":\"More [here](https://example.com/d)\"}]}" +
                "]}\n```"
        )
        tap("Read", "the note"); tap("Row", "one"); tap("More", "here")
        assertEquals(listOf("https://example.com/n", "https://example.com/l", "https://example.com/d"), opened)
    }

    @Test fun `a link in a plain ui list item opens`() {
        reply("```ui\n{\"type\":\"list\",\"items\":[\"See [this](https://example.com/p) now\"]}\n```")
        tap("See", "this")
        assertEquals(listOf("https://example.com/p"), opened)
    }
}
