package dev.dickey.hearth.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import dev.dickey.hearth.DrawerKeyboardGuard
import dev.dickey.hearth.feature.shell.DrawerActions
import dev.dickey.hearth.feature.shell.DrawerPanel
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.launch
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.13.2: opening the drawer, by the button or by a swipe, leaves no text field focused and none to focus. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class DrawerKeyboard1132Test {
    @get:Rule val rule = createComposeRule()

    private lateinit var open: () -> Unit
    private val focus = FocusRequester()
    @Volatile private var hasFocus = false

    private fun host() {
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
            val drawer = rememberDrawerState(DrawerValue.Closed)
            val scope = rememberCoroutineScope()
            open = { scope.launch { drawer.open() } }
            DrawerKeyboardGuard(drawer)
            ModalNavigationDrawer({ DrawerPanel(emptyList(), null, 0, true, DrawerActions()) }, drawerState = drawer) {
                Box(Modifier.fillMaxSize()) { BasicTextField("", {}, Modifier.focusRequester(focus).onFocusChanged { hasFocus = it.isFocused }.fillMaxSize().semantics { contentDescription = "Composer" }) }
            }
        } }
        rule.waitForIdle()
        rule.runOnUiThread { focus.requestFocus() }
        rule.waitForIdle()
        org.junit.Assert.assertTrue("precondition: the composer has focus", hasFocus)
    }

    private fun noFocusedField() {
        org.junit.Assert.assertFalse("composer lost focus", hasFocus)
        rule.onNodeWithContentDescription("Search chats").assertHasClickAction()
        rule.onAllNodes(hasSetTextAction() and hasContentDescription("Search chats")).assertCountEquals(0)
    }

    @Test fun `the button path leaves nothing focused and the search is only a row`() {
        host()
        rule.runOnUiThread { open() }
        rule.waitForIdle()
        noFocusedField()
    }

    @Test fun `the swipe path leaves nothing focused`() {
        host()
        rule.onRoot().performTouchInput { swipeRight() }
        rule.waitForIdle()
        noFocusedField()
    }

    @Test fun `tapping the search row swaps in a focused field`() {
        host()
        rule.runOnUiThread { open() }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Search chats").performClick()
        rule.waitForIdle()
        rule.onNode(hasSetTextAction() and hasContentDescription("Search chats")).assertIsFocused()
    }
}
