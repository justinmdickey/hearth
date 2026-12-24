package dev.dickey.hearth.picks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.data.InboxApproval
import dev.dickey.hearth.data.InboxCounts
import dev.dickey.hearth.data.InboxItem
import dev.dickey.hearth.data.InboxList
import dev.dickey.hearth.data.InboxRepository
import dev.dickey.hearth.data.InboxState
import dev.dickey.hearth.feature.chat.ApprovalCardView
import dev.dickey.hearth.feature.inbox.InboxActions
import dev.dickey.hearth.feature.inbox.InboxLogic
import dev.dickey.hearth.feature.inbox.InboxScreen
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.feature.inbox.TapClock
import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.model.ConnectorAsk
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/** A clock on which every button has long been still, for tests that are about something else. */
internal fun patient(): TapClock { var t = 0L; return TapClock({ t += 1000; t }, { t += 1000; t }) }

/** "Always allow" in the Inbox, and the short wait before Allow acts on the card in a chat. Invented connectors only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
class AlwaysTest {
    @get:Rule val rule = createComposeRule()
    private val now = 1_798_003_600_000
    private val ask = ConnectorAsk("Example_Mail", "Example Mail", "send_message", canAlways = true)
    private fun letter(lines: Int) = "Connector: Example Mail\nTool: send_message\n\n" + (1..lines).joinToString("\n") { "line $it" }
    private fun item(n: Int, detail: String, connector: ConnectorAsk? = ask) = InboxItem("a$n", ChatSummary("c$n", "Letter $n", profileId = "work", lastAt = now),
        approval = InboxApproval("a$n", "c$n", "send_message", "connector", "use Example Mail: send_message", detail, false, detail.length, now, now + 200_000, connector), index = 1, count = 1)
    private fun state(vararg i: InboxItem) = InboxState(available = true, profile = "work", list = InboxList(now, i.toList(), InboxCounts(i.size)), asked = true)
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private fun shoot(name: String) {
        for (t in listOf(ThemeChoice.Dark, ThemeChoice.Light)) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/picks/$name-${t.name.lowercase()}.png", RoborazziOptions()) }
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }

    // ---- what is sent

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun tearDown() = scope.cancel()
    private val said = CopyOnWriteArrayList<String>()
    private fun repo(refuse: ProjectsException? = null) = InboxRepository(
        ChatsApi(OkHttpClient(), { "work" }) { null }, hasInbox = { true }, profile = { "work" }, others = { emptyList() },
        answerApproval = { id, allow -> said += "$id $allow" }, isGone = { false }, setAlways = { p, a -> refuse?.let { throw it }; said += "$p ${a.id} ${a.tool}" },
        server = { null }, cache = null, frames = MutableSharedFlow(), connected = MutableSharedFlow(), scope = scope, clock = { now },
    ).also { r ->
        // The list is put there as the server's: these tests are about the answer.
        @Suppress("UNCHECKED_CAST") (InboxRepository::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(r) as kotlinx.coroutines.flow.MutableStateFlow<InboxState>).value = state(item(1, letter(2)))
    }

    @Test fun `the server is told first, then the question is answered`() = runBlocking {
        val r = repo(); var done = 0
        assertNotNull(r.answer(item(1, letter(2)), true, always = true) { done++ }?.also { it.join() })
        assertEquals(listOf("work Example_Mail send_message", "a1 true"), said); assertEquals(1, done)
    }

    @Test fun `refused - nothing is answered, the server's words show, and Allow still works`() = runBlocking {
        val r = repo(ProjectsException("This one always asks.", 409, "conflict")); var done = 0
        r.answer(item(1, letter(2)), true, always = true) { done++ }!!.join()
        assertTrue(said.isEmpty()); assertEquals(0, done); assertEquals("This one always asks.", r.state.value.note); assertTrue(r.state.value.answering.isEmpty())
        r.answer(item(1, letter(2)), true)!!.join(); assertEquals(listOf("a1 true"), said)
    }

    @Test fun `never for a tool the server did not offer it for, or one that deletes`() {
        val r = repo()
        assertNull(r.answer(item(1, letter(2), ask.copy(canAlways = false)), true, always = true)); assertNull(r.answer(item(1, letter(2), ask.copy(destructive = true)), true, always = true))
        assertNull(r.answer(item(1, "ls", null), true, always = true)); assertTrue(said.isEmpty())
    }

    // ---- the row

    @Test fun `the row offers it however long the request is, under the rule of the card`() {
        val always = mutableListOf<String>(); var up = 0L
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(360.dp, 800.dp).background(Hearth.colors.background)) {
            InboxScreen(state(item(1, letter(9)), item(2, letter(10))), true, emptyList(), now, InboxActions(onAlways = { always += it.id }), uptime = { up }, landed = { up })
        } } }
        rule.waitForIdle()
        rule.onNodeWithTag("allow-a1").assertExists(); rule.onNodeWithTag("allow-a2").assertExists()
        rule.onNodeWithTag("always-a2").assertExists(); rule.onNodeWithText("1 more line").assertExists(); assertFalse(InboxLogic.mayAlways(item(3, letter(1), ask.copy(canAlways = false)).approval!!))
        rule.onNodeWithTag("always-a1").assertHeightIsAtLeast(48.dp).performClick(); assertEquals("only just there", emptyList<String>(), always)
        up += 500; rule.onNodeWithTag("always-a1").performClick(); assertEquals(listOf("a1"), always)
        shoot("inbox-always")
    }

    // ---- the card in the chat

    @Test fun `Allow and Always allow wait until the card has been still, Deny does not`() {
        var up = 10_000L; val got = mutableListOf<String>(); var gap by mutableStateOf(0)
        val card = ApprovalCard("a", "use it", letter(1), tool = "send_message", connector = ask)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { CompositionLocalProvider(LocalTapClock provides TapClock({ up }, { up })) { Column(Modifier.size(360.dp, 800.dp).padding(16.dp)) {
            Spacer(Modifier.height(gap.dp)); ApprovalCardView(card, { got += "allow" }, { got += "deny" }, { got += "always" })
        } } } }
        fun all() = listOf("Allow", "Always allow", "Deny").forEach { rule.onNodeWithText(it).performClick() }
        rule.waitForIdle(); up += 399
        all(); assertEquals("it has just appeared", listOf("deny"), got); got.clear()
        up += 1; all(); assertEquals(listOf("allow", "always", "deny"), got); got.clear()
        gap = 40; rule.waitForIdle()
        all(); assertEquals("it has just moved", listOf("deny"), got); got.clear()
        up += 400; all(); assertEquals(listOf("allow", "always", "deny"), got)
    }
}
