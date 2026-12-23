package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.chat.KeptSend
import dev.dickey.hearth.feature.chat.SendHub
import dev.dickey.hearth.feature.chat.SendLedger
import dev.dickey.hearth.feature.chat.UserBubble
import dev.dickey.hearth.feature.shell.DrawerActions
import dev.dickey.hearth.feature.shell.DrawerPanel
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A message nobody can say the server took: shown as not sent, to send again or to let go. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class ScreensSendKeptTest {
    @get:Rule val rule = createComposeRule()

    @Test fun notSentWithRetryAndRemove() {
        var resent = 0
        var removed = 0
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, 260.dp).background(Hearth.colors.background)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        UserBubble(UserItem("u1", "Is the gate latch fixed?"))
                        UserBubble(UserItem("q1", "And water the raised beds", failed = true), onResend = { resent++ }, onRemove = { removed++ })
                    }
                }
            }
        }
        rule.onRoot().captureRoboImage("../docs/screenshots/send-kept/not-sent-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/send-kept/not-sent-light.png", RoborazziOptions())
        rule.onNodeWithText("Not sent").assertIsDisplayed()
        rule.onNodeWithText("Retry").performClick()
        rule.onNodeWithText("Remove").performClick()
        assertEquals(1, resent)
        assertEquals(1, removed)
    }

    @get:Rule val tmp = TemporaryFolder()

    /** The drawer marks a chat that holds a message shown as not sent, and says once that a waiting message was removed. */
    @Test fun drawerMarksAChatWithANotSentMessage() {
        val today = LocalDate.of(2026, 12, 20)
        fun at(d: LocalDate, h: Int = 10) = d.atTime(h, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val chats = listOf(
            ChatSummary("c1", "Dinner plans", lastAt = at(today, 9)),
            ChatSummary("c2", "Fix the garden gate", lastAt = at(today, 8)),
            ChatSummary("c3", "Quarterly plan", unread = true, lastAt = at(today.minusDays(1))),
        )
        // Which chats are marked comes from the kept messages: one in doubt, one written for another address; never one that just waits.
        val ledger = SendLedger(tmp.newFolder("outbox"))
        ledger.put(KeptSend("m-1", "c2", "c2", "http://here.invalid", text = "is the latch fixed", state = KeptSend.UNSENT))
        ledger.put(KeptSend("m-2", "c3", "c3", "http://old.invalid", text = "typed at the old address", state = KeptSend.QUEUE))
        ledger.put(KeptSend("m-3", "c1", "c1", "http://here.invalid", text = "just waiting", state = KeptSend.QUEUE))
        val marked = ledger.notSentChats("http://here.invalid")
        assertEquals(setOf("c2", "c3"), marked)
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, 520.dp).background(Hearth.colors.background).testTag("shot")) { DrawerPanel(chats, "c1", 0, true, DrawerActions(), today = today, notSent = marked, note = SendHub.CHAT_GONE) }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("shot").captureRoboImage("../docs/screenshots/send-kept/drawer-not-sent-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onNodeWithTag("shot").captureRoboImage("../docs/screenshots/send-kept/drawer-not-sent-light.png", RoborazziOptions())
        assertEquals(2, rule.onAllNodesWithText("Not sent").fetchSemanticsNodes().size)
        rule.onNodeWithText(SendHub.CHAT_GONE).assertIsDisplayed()
    }
}
