package dev.dickey.hearth.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.feature.home.MenuLayout
import dev.dickey.hearth.feature.home.MenuNow
import dev.dickey.hearth.feature.home.MenuPart
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.feature.inbox.TapClock
import dev.dickey.hearth.feature.shell.ChatsPage
import dev.dickey.hearth.feature.shell.DrawerActions
import dev.dickey.hearth.feature.shell.DrawerInbox
import dev.dickey.hearth.feature.shell.DrawerPanel
import dev.dickey.hearth.feature.shell.DrawerProjects
import dev.dickey.hearth.feature.shell.HiddenMenuPage
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectState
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
import java.time.LocalDate
import java.time.ZoneId

/** The side menu as the assistant arranged it. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class MenuLayoutTest {
    @get:Rule val rule = createComposeRule()
    private val today = LocalDate.of(2027, 1, 5)
    private val now = today.atTime(14, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val chats = listOf(ChatSummary("n1", "A bike that fits", lastAt = now - 60_000), ChatSummary("n2", "Paint colors", lastAt = now - 90_000_000))
    private val projects = DrawerProjects(listOf(Project("p1", "personal", "Soda tracker", state = ProjectState.Idle, lastWorkedAt = now)), now = now)
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var big by mutableStateOf(1f)
    private var up = 10_000L
    private val got = ArrayList<String>()
    private val actions = DrawerActions({ id, _ -> got += id }, {}, { got += "files" }, { got += "brain" }, { got += "controls" }, { got += "settings" })
    private fun show(content: @Composable () -> Unit) = rule.setContent {
        val d = LocalDensity.current
        HearthTheme(theme, AccentChoice.Gold) { CompositionLocalProvider(LocalDensity provides Density(d.density, big), LocalTapClock provides TapClock({ up }, { up })) { Box(Modifier.size(360.dp, 800.dp).background(Hearth.colors.background)) { content() } } }
    }
    @Composable private fun Menu(menu: MenuLayout?, projects: DrawerProjects? = this.projects, profile: String = "personal") =
        DrawerPanel(chats, "n1", 1, true, actions, today = today, projects = projects, inbox = DrawerInbox(2) { got += "inbox" }, arranged = MenuNow(profile, menu))
    private fun shoot(name: String) {
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/layout/$name-$n.png", RoborazziOptions()) }
        theme = ThemeChoice.Dark; big = 1.6f; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/layout/$name-large.png", RoborazziOptions()); big = 1f; rule.waitForIdle()
    }
    private fun top(text: String) = rule.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y
    private fun inOrder(vararg texts: String) = texts.map(::top).let { assertEquals(it.sorted(), it) }
    /** What no layout can take away. */
    private fun fixed() {
        rule.onNodeWithTag("drawer-inbox").assertIsDisplayed(); rule.onNodeWithText("Hearth").assertIsDisplayed(); rule.onNodeWithContentDescription("Search chats").assertIsDisplayed(); rule.onNodeWithText("Controls").assertIsDisplayed()
        assertTrue(rule.onNodeWithTag("drawer-inbox").fetchSemanticsNode().positionInRoot.y < top("Controls"))
    }

    @Test fun `named parts come first, the rest follow, the hidden are gone`() {
        var menu by mutableStateOf<MenuLayout?>(null)
        show { Menu(menu) }
        inOrder("Soda tracker", "A bike that fits", "Files"); assertEquals("in one row at the bottom", top("Files"), top("Brain")); fixed()
        menu = MenuLayout(listOf(MenuPart.Files, MenuPart.Chats), setOf(MenuPart.Brain)); rule.waitForIdle(); up += 1000
        inOrder("Files", "A bike that fits", "Soda tracker", "Controls"); rule.onNodeWithText("Brain").assertDoesNotExist(); fixed()
        shoot("menu")
        rule.onNodeWithText("Files").assertHeightIsAtLeast(0.dp).performClick(); rule.onNodeWithText("Controls").performClick(); assertEquals(listOf("files", "controls"), got)
    }

    @Test fun `with everything hidden that can be, the rest still opens`() {
        show { Menu(MenuLayout(emptyList(), MenuPart.entries.toSet() - MenuPart.Controls)) }
        for (t in listOf("Files", "Brain", "Soda tracker", "A bike that fits")) rule.onNodeWithText(t).assertDoesNotExist()
        fixed(); up += 1000
        rule.onNodeWithTag("drawer-inbox").performClick(); rule.onNodeWithText("Controls").performClick(); rule.onNodeWithText("Hearth").performClick(); assertEquals(listOf("inbox", "controls", "settings"), got)
    }

    @Test fun `on a server without projects`() {
        show { Menu(MenuLayout(listOf(MenuPart.Projects, MenuPart.Chats), setOf(MenuPart.Files)), projects = null) }
        inOrder("A bike that fits", "Brain"); rule.onNodeWithText("Files").assertDoesNotExist(); fixed()
    }

    @Test fun `it does not move under a finger, and a tap right after a change does nothing`() {
        var menu by mutableStateOf<MenuLayout?>(null)
        show { Menu(menu) }
        // The first drawing is no change: a tap counts at once.
        rule.onNodeWithText("Files").performClick(); assertEquals(listOf("files"), got); got.clear()
        val was = top("A bike that fits")
        rule.onNodeWithText("A bike that fits").performTouchInput { down(center) }
        menu = MenuLayout(listOf(MenuPart.Files, MenuPart.Brain), emptySet()); rule.waitForIdle(); assertEquals(was, top("A bike that fits"))
        rule.onNodeWithText("A bike that fits").performTouchInput { up() }; rule.waitForIdle(); assertEquals(listOf("n1"), got); got.clear()
        assertTrue(top("Files") < top("A bike that fits")); up += 100
        rule.onNodeWithText("Files").performClick(); assertEquals(emptyList<String>(), got)
        up += 400; rule.onNodeWithText("Files").performClick(); assertEquals(listOf("files"), got)
    }

    @Test fun `what is hidden opens from its page`() {
        val opened = ArrayList<MenuPart>(); var hidden by mutableStateOf(listOf(MenuPart.Chats, MenuPart.Files))
        show { HiddenMenuPage(hidden, { opened += it }) {} }
        rule.onNodeWithText("Files").assertHeightIsAtLeast(0.dp).performClick(); rule.onNodeWithText("Chats").performClick(); assertEquals(listOf(MenuPart.Files, MenuPart.Chats), opened)
        hidden = emptyList(); rule.waitForIdle(); rule.onNodeWithText("Nothing is hidden").assertIsDisplayed(); rule.onNodeWithText(LayoutLogic.HIDDEN).assertIsDisplayed()
    }

    @Test fun `the chats as a page`() {
        show { ChatsPage(chats, null, actions, today = today) {} }
        shoot("chats"); rule.onNodeWithText("Paint colors").performClick(); assertEquals(listOf("n2"), got)
    }
}
