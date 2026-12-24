package dev.dickey.hearth.picks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.InboxState
import dev.dickey.hearth.feature.brain.AutomationsContent
import dev.dickey.hearth.feature.inbox.InboxActions
import dev.dickey.hearth.feature.inbox.InboxScreen
import dev.dickey.hearth.inbox.FakeInbox
import dev.dickey.hearth.inbox.FakeInbox.Companion.T0
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.Automation
import dev.dickey.hearth.net.InboxParse
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A reminder in the Inbox, and an automation that happens once. Both themes. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class RemindersScreenTest {
    @get:Rule val rule = createComposeRule()
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private fun show(content: @Composable () -> Unit) = rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
    private fun shoot(name: String) {
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/picks/$name-$n.png", RoborazziOptions()) }
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }
    private fun reminder(id: String, text: String, late: Boolean = false) = row(JsonObject(chat(id, "Reminders", "personal", "needs_you", "reminder", since = T0) + ("reminder" to buildJsonObject { put("text", text); put("at", T0); put("due", T0 - 7_200_000); put("late", late) })))

    @Test fun `the Inbox row says the reminder and opens its chat`() {
        val got = mutableListOf<String>(); var up = 10_000L
        val rows = listOf(reminder("r1", "Call the bank about the card, and ask for a new one while you are at it"), reminder("r2", "Water the plants", late = true), row(chat("c4", "Seed order", "personal", "unseen", since = T0, preview = "Ordered the beans")))
        val state = InboxState(available = true, profile = "personal", list = InboxParse.list(FakeInbox().also { it.items["personal"] = rows }.list("personal"), "personal"), asked = true)
        show { InboxScreen(state, true, emptyList(), T0 + 60_000, InboxActions(onOpen = { got += it.chat.id }), uptime = { up }, landed = { up }) }
        rule.waitForIdle(); up += 5_000
        rule.onNodeWithText("Call the bank about the card, and ask for a new one while you are at it").performClick(); assertEquals(listOf("r1"), got)
        shoot("reminders-inbox")
    }

    private val once = Automation("1", "Bank", "Friday, March 6 at 9:00 AM", prompt = "Call the bank", enabled = true, once = true, remind = true)
    @Test fun `an automation that happens once shows when, and has no days to choose`() {
        var saved: Automation? = null
        show { AutomationsContent(listOf(once, once.copy(id = "2", name = "Dentist", whenText = "Done \u00b7 Monday, March 2 at 8:00 AM", enabled = false, done = true), Automation("3", "News", "Every day at 8:00 AM", "0 8 * * *", enabled = true)), {}, {}, { saved = it }, {}) }
        shoot("reminders-automations")
        rule.onNodeWithText("Bank").performClick(); rule.onNodeWithText("Tell me").assertDoesNotExist(); rule.onNodeWithText("Friday, March 6 at 9:00 AM").assertIsDisplayed()
        shoot("reminders-automation")
        rule.onNodeWithText("When").performClick(); rule.onNodeWithText("Weekdays").assertDoesNotExist()
        rule.onNodeWithText("On").performClick(); assertEquals(once.copy(enabled = false), saved)
    }
}
