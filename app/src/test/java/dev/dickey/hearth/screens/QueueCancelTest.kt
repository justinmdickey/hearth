package dev.dickey.hearth.feature

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.Composer
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Issue #6: the messages that waited for a running run are counted above the composer, with one way out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class QueueCancelTest {
    @get:Rule val rule = createComposeRule()

    private fun host(queued: Int, actions: ChatActions): @Composable () -> Unit = {
        HearthTheme(dev.dickey.hearth.ui.theme.ThemeChoice.Dark, dev.dickey.hearth.ui.theme.AccentChoice.Gold) {
            Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(8.dp)) {
                Composer(ComposerState(), null, offline = false, a = actions, queued = queued)
            }
        }
    }

    @Test fun `one queued message says so and offers Clear`() {
        var cleared = 0
        rule.setContent(host(1, ChatActions(onClearQueue = { cleared++ })))
        rule.onNodeWithText("1 message waiting for the next step").assertExists()
        rule.onNodeWithText("Clear").performClick()
        assertEquals(1, cleared)
    }

    @Test fun `several queued messages are counted`() {
        rule.setContent(host(3, ChatActions()))
        rule.onNodeWithText("3 messages waiting for the next step").assertExists()
        rule.onNodeWithText("Clear").assertExists()
    }

    @Test fun `nothing shows when the queue is empty`() {
        rule.setContent(host(0, ChatActions()))
        rule.onNodeWithText("Clear").assertDoesNotExist()
    }
}