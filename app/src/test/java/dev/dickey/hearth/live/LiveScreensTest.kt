package dev.dickey.hearth.live

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.LayoutState
import dev.dickey.hearth.data.LivesState
import dev.dickey.hearth.feature.home.HomeActions
import dev.dickey.hearth.feature.home.HomeContent
import dev.dickey.hearth.feature.home.HomeUi
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.feature.inbox.TapClock
import dev.dickey.hearth.feature.live.LiveList
import dev.dickey.hearth.feature.live.LiveListActions
import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.feature.live.LiveMenu
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.AskStep
import dev.dickey.hearth.ui.components.Asks
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Live cards on Home and their page: what a tap does, what new values leave alone, and pictures. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1100dp-xxhdpi")
class LiveScreensTest {
    @get:Rule val rule = createComposeRule()
    private val now = liveFixture.long("now")!!
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var big by mutableStateOf(1f)
    private var up = 10_000L
    private fun show(content: @Composable () -> Unit) = rule.setContent {
        val d = LocalDensity.current
        HearthTheme(theme, AccentChoice.Teal) { CompositionLocalProvider(LocalDensity provides Density(d.density, big), LocalTapClock provides TapClock({ up }, { up })) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
    }
    private fun save(name: String) = rule.onRoot().captureRoboImage("../docs/screenshots/live/$name.png", RoborazziOptions())
    private fun shoot(name: String) {
        theme = ThemeChoice.Dark; rule.waitForIdle(); save("$name-dark"); theme = ThemeChoice.Light; rule.waitForIdle(); save("$name-light")
        theme = ThemeChoice.Dark; big = 1.6f; rule.waitForIdle(); save("$name-large"); big = 1f; rule.waitForIdle()
    }
    private fun home(vararg cards: String, connected: Boolean = true) = HomeUi(LayoutState(available = true, profile = "personal", rev = 4, layout = LayoutLogic.read(liveHome(*cards))), now = now, connected = connected)

    @Test fun `fresh, old, off, and a graph with a gap`() { show { HomeContent(home("ok", "stale", "off", "graph"), HomeActions(onRefresh = {})) }; shoot("home") }
    @Test @Config(qualifiers = "w411dp-h1000dp-xxhdpi") fun `without a connection, and one that is gone`() { show { HomeContent(home("ok", "stale", "removed", "misfit", connected = false), HomeActions(onRefresh = {})) }; shoot("home-offline") }

    @Test fun `the line offers to refresh and the way to the switch`() {
        val got = ArrayList<String>()
        show { HomeContent(home("ok"), HomeActions(onRefresh = { got += "refresh $it" }, onLiveCards = { got += "list" })) }
        up += 1000
        rule.onNodeWithTag("live-line").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText(LiveLogic.REFRESH).performClick(); rule.waitForIdle()
        rule.onNodeWithTag("live-line").performClick(); rule.onNodeWithText(LiveLogic.TITLE).performClick(); rule.waitForIdle()
        assertEquals(listOf("refresh wgt_0000000000000001", "list"), got)
    }

    @Test fun `one that is off is not refreshed, and without the feature nothing can be tapped`() {
        var a by mutableStateOf(HomeActions(onRefresh = {}))
        show { HomeContent(home("off"), a) }
        up += 1000
        rule.onNodeWithTag("live-line").performClick(); rule.onNodeWithText(LiveLogic.TITLE).assertExists(); rule.onNodeWithText(LiveLogic.REFRESH).assertDoesNotExist()
        rule.onNodeWithText(LiveLogic.TITLE).performClick(); rule.waitForIdle()
        a = HomeActions(); rule.waitForIdle(); rule.onNodeWithTag("live-line").assertDoesNotExist(); rule.onNodeWithText("Switched off", substring = true).assertExists()
    }

    @Test fun `new values change in place, and a tap right after them counts`() {
        val first = home("stale", "graph", "ok"); var u by mutableStateOf(first); val got = ArrayList<String>()
        show { HomeContent(u, HomeActions(onRefresh = { got += it })) }
        up += 1000
        val lines = rule.onAllNodes(hasTestTag("live-line"))
        lines[2].performScrollTo(); rule.waitForIdle()
        val before = lines[2].fetchSemanticsNode().let { it.id to it.positionInRoot }
        val doc = parseObject(liveHome("stale", "graph", "ok").toString().replace("\"value\":41,", "\"value\":57,"))
        u = first.copy(state = first.state.copy(layout = LayoutLogic.read(doc)), now = now + 30_000); rule.waitForIdle()
        rule.onNodeWithText("57", substring = true).assertExists()
        assertEquals("nothing moved, and it is the same one", before, lines[2].fetchSemanticsNode().let { it.id to it.positionInRoot })
        up += 50; lines[2].performClick(); rule.onNodeWithText(LiveLogic.REFRESH).performClick(); assertEquals(1, got.size)
    }

    @Test fun `the page - a switch each, the script on request, and Delete asks first`() {
        val got = ArrayList<String>(); val st = LivesState(mapOf("personal" to LiveLogic.list(liveFixture)))
        show { Column { AppHeader(LiveLogic.TITLE, onBack = {}); LiveList(st, "personal", now, true, LiveListActions({ w, on -> got += "${w.name} $on" }, { got += "refresh ${it.name}" }, { got += "delete ${it.name}" })) } }
        shoot("list")
        rule.onNodeWithText(LiveLogic.SCRIPT).assertDoesNotExist()
        rule.onNode(hasContentDescription("Keep Disk up to date")).performClick()
        rule.onNodeWithText("Disk").performClick(); rule.onNodeWithText(LiveLogic.SCRIPT).assertExists(); shoot("list-open")
        rule.onNodeWithText(LiveLogic.REFRESH).performClick()
        rule.onNodeWithText("Delete\u2026").performClick(); rule.onNodeWithText("Delete this live card?").assertExists(); rule.onNodeWithText("Cancel").performClick(); rule.waitForIdle()
        assertEquals(listOf("Disk false", "refresh Disk"), got)
        rule.onNodeWithText("Delete\u2026").performClick(); rule.onNodeWithText("Delete").performClick(); assertEquals("delete Disk", got.last())
    }

    @Test fun `an empty page, and one that could not be read`() {
        var st by mutableStateOf(LivesState(mapOf("personal" to emptyList())))
        show { LiveList(st, "personal", now, true, LiveListActions()) }
        rule.onNodeWithText(LiveLogic.NONE).assertExists(); save("list-empty")
        st = LivesState(problem = "Couldn\u2019t reach the server"); rule.waitForIdle(); rule.onNodeWithText("Try again").assertExists()
    }

    @Test @Config(qualifiers = "w360dp-h420dp-xxhdpi") fun `the sheets`() {
        var ask by mutableStateOf(false)
        show { Box(Modifier.fillMaxSize().background(Hearth.colors.raised)) { if (ask) AskStep(Asks.liveCard("Disk"), {}, {}) else LiveMenu("Disk", {}, {}) } }
        shoot("menu"); ask = true; shoot("delete")
    }
}
