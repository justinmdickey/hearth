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
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.InboxState
import dev.dickey.hearth.data.QuestionClosed
import dev.dickey.hearth.data.QuestionsState
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.QuestionCard
import dev.dickey.hearth.feature.chat.QuestionText
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.inbox.InboxActions
import dev.dickey.hearth.feature.inbox.InboxLogic
import dev.dickey.hearth.feature.inbox.InboxScreen
import dev.dickey.hearth.feature.inbox.RowKind
import dev.dickey.hearth.feature.inbox.Swipe
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.inbox.FakeInbox
import dev.dickey.hearth.inbox.FakeInbox.Companion.T0
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.Asked
import dev.dickey.hearth.model.Question
import dev.dickey.hearth.net.InboxParse
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A question in the chat and in the Inbox: its answers, "Something else", and what a settled one looks like. Both themes. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class QuestionScreenTest {
    @get:Rule val rule = createComposeRule()
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private fun show(content: @Composable () -> Unit) = rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
    private fun shoot(name: String) {
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/picks/$name-$n.png", RoborazziOptions()) }
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }

    private val asked = Asked("personal", Question("q1", "c1", "Both quotes are in. Which fence should I order?", listOf("Cedar, ready in a week", "Pine, ready tomorrow", "Wait for a third quote"), T0))
    private val talk = Transcript(items = listOf(
        UserItem("u:1", "Get the fence ordered, please."),
        StepItem("t:1", StepKind.Tool, "bash", status = StepStatus.Done, startedAt = 1000, endedAt = 9000),
    ))
    private fun chatOf(card: QuestionCard, onAnswer: (String) -> Unit = {}, connection: String? = null) = show {
        var seq by androidx.compose.runtime.remember { mutableStateOf(0) }
        ChatContent(connection, ChatState(attached = true, transcript = talk), 0L, ComposerState(dictationAvailable = true, writeSeq = seq), ChatActions(header = ChatHeaderUi(id = "c1", title = "Fence"), modelName = "Opus", questions = listOf(card), onAnswer = { _, l -> onAnswer(l) }, onWrite = { seq++ }))
    }

    @Test fun `the card - an answer goes as it is written, and Something else is the message box`() {
        val got = mutableListOf<String>()
        chatOf(QuestionCard(asked), { got += it })
        rule.onNodeWithText("Pine, ready tomorrow").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("Pine, ready tomorrow"), got)
        shoot("question-chat")
        rule.onNodeWithText("Something else").assertHeightIsAtLeast(48.dp).performClick(); rule.waitForIdle()
        rule.onNode(hasSetTextAction()).assertIsFocused()
        assertEquals(1, got.size)
    }

    @Test fun `while an answer is on its way nothing else can be tapped, nor without a connection`() {
        val got = mutableListOf<String>()
        chatOf(QuestionCard(asked, sending = "Pine, ready tomorrow"), { got += it })
        for (a in asked.q.answers) rule.onNode(hasText(a) and hasClickAction()).assertIsNotEnabled()
        rule.mainClock.autoAdvance = false; shoot("question-sending")
    }

    @Test fun `an answer that did not go says why, with the answers still there`() {
        chatOf(QuestionCard(asked, note = "This project is being shipped. Try again in a minute."))
        rule.onNodeWithText("This project is being shipped. Try again in a minute.").assertExists(); rule.onNode(hasText("Pine, ready tomorrow") and hasClickAction()).assertExists()
        shoot("question-refused")
    }

    @Test fun `settled elsewhere - what was answered, and nothing to tap`() {
        chatOf(QuestionCard(asked, open = false, note = "This question was already answered.", answered = "Cedar, ready in a week"))
        rule.onNodeWithText("This question was already answered. Answer: Cedar, ready in a week").assertExists()
        rule.onNodeWithText("Something else").assertDoesNotExist()
        shoot("question-settled")
    }

    @Test fun `the question is the end of the chat, not Ended without a reply`() {
        fun notes(q: List<QuestionCard>) = ChatLogic.rows(talk, null, questions = q)
        assertTrue(notes(emptyList()).any { it is Row.Note && it.text == ChatLogic.NO_REPLY })
        val rows = notes(listOf(QuestionCard(asked)))
        assertTrue(rows.none { it is Row.Note }); assertTrue(rows.last() is Row.Ask)
        assertTrue("nor when it was settled elsewhere", notes(listOf(QuestionCard(asked, open = false))).none { it is Row.Note })
        assertTrue("answered in the chat after it", ChatLogic.rows(Transcript(items = listOf(AssistantItem("a:1", "Done."))), null).none { it is Row.Ask })
    }

    @Test fun `a chat shows its own questions only`() {
        val other = asked.copy(q = asked.q.copy(id = "q2", chatId = "c2"))
        val s = QuestionsState(waiting = mapOf("q1" to asked, "q2" to other), answering = mapOf("q1" to "Pine, ready tomorrow"), closed = mapOf("q3" to QuestionClosed(asked.copy(q = asked.q.copy(id = "q3")), "Settled.", null)))
        val cards = QuestionText.cards(s, "c1")
        assertEquals(listOf("q1" to true, "q3" to false), cards.map { it.q.id to it.open }); assertEquals("Pine, ready tomorrow", cards[0].sending)
        assertTrue(QuestionText.cards(s, "").isEmpty())
    }

    // ---- Inbox
    private fun questionRow(chat: JsonObject, q: Question) = JsonObject(row(chat) + ("question" to FakePicks.Q(q.id, "personal", q.chatId, q.question, q.answers, q.createdAt).json()))
    private fun inbox(vararg rows: JsonObject) = InboxState(available = true, profile = "personal", list = InboxParse.list(FakeInbox().also { it.items["personal"] = rows.toList() }.list("personal"), "personal"), asked = true)
    private val fence get() = questionRow(chat("c1", "Fence", "personal", "needs_you", "question", since = T0), asked.q)

    @Test fun `the Inbox row - the question, its answers, and no swipe that settles it`() {
        val r = InboxLogic.rows(inbox(fence).items, "personal", emptySet(), emptyList(), T0 + 60_000).single()
        assertEquals(RowKind.Question, r.kind); assertEquals(asked.q.question, r.second); assertNull(r.swipeRight); assertEquals(Swipe.Snooze, r.swipeLeft)
        val got = mutableListOf<String>(); var now = 10_000L
        show { InboxScreen(inbox(fence, row(chat("c4", "Seed order", "personal", "unseen", since = T0, preview = "Ordered the beans"))), true, emptyList(), T0 + 60_000,
            InboxActions(onOpen = { got += "open" }, onAnswer = { i, l -> got += "${i.question!!.id} $l" }, onWrite = { got += "write" }), uptime = { now }, landed = { now }) }
        rule.waitForIdle()
        rule.onNodeWithTag("answer-1-c1").performClick()
        assertTrue("what has just appeared cannot be tapped", got.isEmpty())
        now += 1000
        rule.onNodeWithTag("answer-1-c1").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("write-c1").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("q1 Pine, ready tomorrow", "write"), got)
        shoot("question-inbox")
    }

    @Test fun `an answer on its way greys the row, a settled question has none`() {
        val st = inbox(fence)
        assertEquals(setOf("c1"), InboxLogic.withQuestions(st, QuestionsState(answering = mapOf("q1" to "x"))).answering)
        assertTrue(InboxLogic.withQuestions(st, QuestionsState(settled = setOf("q1"))).items.isEmpty())
        assertEquals("the next question of the same chat is there", 1, InboxLogic.withQuestions(st, QuestionsState(settled = setOf("q0"))).items.size)
    }

    @Test fun `a question the app cannot read is still something that needs you`() {
        val odd = JsonObject(row(chat("c1", "Fence", "personal", "needs_you", "question")) + ("question" to JsonObject(emptyMap())))
        assertEquals(RowKind.Unknown, InboxLogic.rows(inbox(odd).items, "personal", emptySet(), emptyList(), T0).single().kind)
    }
}
