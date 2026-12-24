package dev.dickey.hearth.screens

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import dev.dickey.hearth.data.ChecksStore
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatItem
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.MarkdownText
import dev.dickey.hearth.feature.chat.SoftStream
import dev.dickey.hearth.feature.chat.SoftPlainText
import dev.dickey.hearth.feature.chat.StreamHandoff
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.reply.ReplyEnv
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** An answer that has ended is there, whole and still, whatever happened to the row that was bringing it in. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h600dp-xhdpi")
class SoftFreezeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val head = "It is the classic base of a"
    private val answer = "$head soup: carrot, celery and onion, cut small and cooked slowly in butter until they are soft."

    @Before fun clock() { rule.mainClock.autoAdvance = false }

    private fun show(content: @Composable () -> Unit) = rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { Box(Modifier.size(390.dp, 600.dp)) { content() } } }
    /** What was written just before is seen at the first of these frames. */
    private fun run(ms: Int) { androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); repeat(ms / 16) { rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() } }
    private fun texts() = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
    private fun shown() = texts().count { it == answer }
    private fun stream(): SoftStream = StreamHandoff.take(answer)!!

    // ---- two rows on one stream. All of this is over before the safety net would act.

    private var text by mutableStateOf(head)
    private var live by mutableStateOf(true)
    private var older by mutableStateOf(true)
    private var newer by mutableStateOf(false)
    private fun rows() = show { Column {
        if (older) key("older") { MarkdownText(text, live) }
        if (newer) key("newer") { MarkdownText(text, live) }
    } }

    @Test fun `the row that stays finishes the answer when the newer one leaves in the middle of it`() {
        rows(); run(160); newer = true; run(64)
        val s = stream(); assertTrue("something still fades", !s.rested)
        text = answer; live = false; run(48); newer = false; run(620)
        assertEquals(1, shown()); assertTrue(s.done && s.rested)
    }

    @Test fun `the newer row carries on when the older one leaves`() {
        rows(); run(160); newer = true; run(64); older = false
        val s = stream(); text = answer; live = false; run(660)
        assertEquals(1, shown()); assertTrue(s.done && s.rested)
    }

    @Test fun `rows that come and go hand the stream on each time`() {
        rows(); run(160)
        repeat(4) { newer = true; run(48); newer = false; run(32) }
        val s = stream(); text = answer; live = false; run(660)
        assertEquals(1, shown()); assertTrue(s.done && s.rested)
    }

    /** Were both to drive it, the older row's shorter text would take back what the newer one has put on screen. */
    @Test fun `one row at a time drives the stream`() {
        var both by mutableStateOf(false)
        show { Column { MarkdownText(head, true); if (both) MarkdownText(answer, false) } }
        run(160); both = true; run(32); val s = stream(); run(640)
        assertTrue(shown() >= 1); assertEquals(answer, s.text); assertTrue(s.done && s.rested)
    }

    // ---- through the real list

    private var items by mutableStateOf(listOf<ChatItem>(UserItem("u:1", "What is this?")))
    private var running by mutableStateOf(true)
    private fun chat() { show { ChatContent(null, ChatState(attached = true, transcript = Transcript(running = running, items = items)), 0L, ComposerState(), ChatActions()) }; run(320) }
    private fun put(vararg i: ChatItem) { items = listOf<ChatItem>(UserItem("u:1", "What is this?")) + i }

    /** At every frame the end can fall on: the first words are out, some of them fade. */
    @Test fun `a short answer that ends right after its first words, under another key, and then another`() {
        chat()
        for (n in 1..14) for (gap in 0..2) {
            put(AssistantItem("a:live:0", "$n$gap $head", streaming = true)); running = true; run(16 * n)
            put(AssistantItem("a:$n$gap:0", "$n$gap $answer", stop = "stop")); run(16 * gap); running = false
            put(AssistantItem("a:x$n$gap:0", "$n$gap $answer", entryId = "e$n$gap", stop = "stop")); run(660)
            assertTrue("after $n frames, $gap between: ${texts()}", "$n$gap $answer" in texts())
        }
    }

    @Test fun `the live row comes back for a moment beside the finished one`() {
        chat()
        put(AssistantItem("a:live:0", head, streaming = true)); run(160)
        put(AssistantItem("a:5:0", answer, stop = "stop")); run(48)
        val s = stream()
        put(AssistantItem("a:5:0", answer, stop = "stop"), AssistantItem("a:live:0", answer, streaming = true)); run(48)
        put(AssistantItem("a:5:0", answer, entryId = "e5", stop = "stop")); running = false; run(620)
        assertEquals(texts().toString(), 1, shown()); assertTrue("still", s.rested)
    }

    // ---- what the server sends

    private fun ev(o: String) = parseObject(o)!!
    private fun said(t: String) = """{"role":"assistant","timestamp":1798003000500,"stopReason":"stop","content":[{"type":"text","text":"$t"}]}"""
    /** Hearth's own engine: the finished message is stored, and only then "starts" and "ends", in frames of their own. */
    private fun ending(t: String = answer) = listOf("""{"type":"entry_appended","entry":{"type":"message","id":"e1","message":${said(t)}}}""", """{"type":"message_start","message":${said(t)}}""", """{"type":"message_end","message":${said(t)}}""", """{"type":"agent_settled"}""").map(::ev)
    private val beginning = listOf("""{"type":"agent_start"}""", """{"type":"message_start","message":${said(head)}}""").map(::ev)

    @Test fun `a message that is here is not started again beside itself`() {
        var t = Transcript(); (beginning + ending()).forEach { e -> t = TranscriptReducer.applyEvent(t, e); assertTrue(t.items.toString(), t.items.size <= 1) }
        assertEquals(listOf("a:1798003000500:0"), t.items.map { it.key })
        // The next message, and one without a time, start as always.
        for (m in listOf("""{"role":"assistant","timestamp":1798003000900,"content":[{"type":"text","text":"More"}]}""", """{"role":"assistant","content":[{"type":"text","text":"More"}]}"""))
            assertEquals("a:live:0", TranscriptReducer.applyEvent(t, ev("""{"type":"message_start","message":$m}""")).items.last().key)
    }

    /** Ticks are saved, a deleted page is marked and a link lands by this id. */
    @Test fun `an answer that ended live keeps the id it was stored under`() {
        var t = Transcript(); (beginning + ending("- [ ] Carrots\\n- [ ] Celery")).forEach { t = TranscriptReducer.applyEvent(t, it) }
        assertEquals("e1", (t.items.single() as AssistantItem).entryId)
        assertTrue("a link to it lands", ChatLogic.place("e1", ChatLogic.rows(t, null), emptySet()) is ChatLogic.Place.At)
        val checks = ChecksStore(null, "s1", CoroutineScope(Dispatchers.Unconfined))
        show { ChatContent(null, ChatState(attached = true, transcript = t), 0L, ComposerState(), ChatActions(), ReplyEnv(checks = checks)) }; run(320)
        rule.onNodeWithText("Carrots", useUnmergedTree = true).performClick(); run(32)
        assertEquals(mapOf("e1:0" to listOf(true, false)), checks.state.value)
    }

    @Test fun `the end of an answer as the server sends it, with frames between`() {
        var t by mutableStateOf(Transcript(items = listOf(UserItem("u:1", "What is this?"))))
        show { ChatContent(null, ChatState(attached = true, transcript = t), 0L, ComposerState(), ChatActions()) }; run(320)
        beginning.forEach { t = TranscriptReducer.applyEvent(t, it) }; run(160)
        ending().forEach { t = TranscriptReducer.applyEvent(t, it); run(32); assertTrue("never twice", texts().count { s -> s.startsWith("It is") } <= 1) }
        run(500); assertEquals(texts().toString(), 1, shown())
    }

    // ---- the safety net

    private fun stuck(plain: Boolean) {
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        show { if (plain) SoftPlainText(text, live, TextStyle(), Color.White) else MarkdownText(text, live) }
        run(160); text = answer; live = false; run(48); assertEquals("still coming in", 0, shown())
        // No frames any more: the app is not on screen.
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED); rule.mainClock.advanceTimeBy(1_500)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED); run(48)
        assertEquals(1, shown())
    }
    @Test fun `an answer that ended while the app was away is whole at once`() = stuck(false)
    @Test fun `a thought that ended while the app was away is whole at once`() = stuck(true)

    @Test fun `an answer nobody brings in any more is there in time all the same`() {
        rows(); run(160); val s = stream(); text = answer; live = false; run(32)
        s.owner = Any(); run(700); assertEquals(0, shown())
        run(420); assertEquals(1, shown()); assertEquals("not taken up again", null, StreamHandoff.take(answer))
    }
}
