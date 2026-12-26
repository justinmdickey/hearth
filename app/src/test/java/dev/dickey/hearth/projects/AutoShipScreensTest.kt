package dev.dickey.hearth.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.feature.chat.AssistantBlock
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.LastRun
import dev.dickey.hearth.feature.projects.AutoShipAsk
import dev.dickey.hearth.feature.projects.AutoShipDialog
import dev.dickey.hearth.feature.projects.AutoShipUi
import dev.dickey.hearth.feature.projects.ProjectPage
import dev.dickey.hearth.feature.projects.ProjectPageActions
import dev.dickey.hearth.feature.projects.ProjectPageUi
import dev.dickey.hearth.feature.projects.ProjectRow
import dev.dickey.hearth.feature.projects.ShipOffer
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.ReleaseFiles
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

/** Auto ship on the project page, and the server's own sentences in a chat, in both themes. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi")
class AutoShipScreensTest {
    @get:Rule val rule = createComposeRule()
    private val fake = FakeProjects()
    private val at = 1_798_003_600_000L
    private var theme by mutableStateOf(ThemeChoice.Dark)

    private fun show(font: Float = 1f, content: @Composable () -> Unit) = rule.setContent {
        HearthTheme(theme, AccentChoice.Gold) { CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, font)) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
    }
    private fun shoot(name: String, dialog: Boolean = false) {
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) {
            theme = t; rule.waitForIdle()
            (if (dialog) rule.onNode(isDialog()) else rule.onRoot()).captureRoboImage("../docs/screenshots/auto-ship/$name-$n.png", RoborazziOptions())
        }
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }
    private fun gone(text: String) = assertEquals("\"$text\" is not shown", 0, rule.onAllNodes(hasText(text)).fetchSemanticsNodes().size)
    private fun p(on: Boolean, changed: List<String> = emptyList()): Project {
        fake.project("p1", "Soda tracker", files = 5, additions = 212, deletions = 40, checks = "passed", checksSummary = "42 tests · 2 min", shipped = "1.3.2", agentsLines = 64, repo = "sam/soda-tracker", updatedAt = at)
        return ProjectParse.project(fake.autoShip("p1", on, "rf1", changed))!!
    }
    private fun ui(p: Project, auto: AutoShipUi? = AutoShipUi(), offline: Boolean = false) = ProjectPageUi(p, now = at, agentsPreview = "# Soda tracker\nA small web page.", offer = ShipOffer(ship = true), autoShip = auto, offline = offline)

    @Test fun `the switch, off and on`() {
        var on by mutableStateOf(false); val asked = ArrayList<Pair<Boolean, ReleaseFiles?>>()
        show { ProjectPage(ui(p(on)), ProjectPageActions(onAutoShip = { b, f -> asked += b to f })) }
        rule.onNodeWithText("Auto ship").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("Ships by itself when AGENTS.md says so and the checks pass").assertExists()
        rule.onNodeWithText("Ship").assertExists()
        shoot("off")
        on = true; rule.waitForIdle(); shoot("on")
        rule.onNodeWithText("Auto ship").performClick()
        assertEquals(listOf(true to ReleaseFiles("rf1"), false to ReleaseFiles("rf1")), asked)
    }

    @Test fun `paused, with the file's name and Resume`() {
        val resumed = ArrayList<ReleaseFiles>()
        show { ProjectPage(ui(p(true, listOf("release.sh"))), ProjectPageActions(onResume = { resumed += it })) }
        rule.onNodeWithText("Auto ship is paused: release.sh changed").performScrollTo().assertExists()
        shoot("paused")
        rule.onNodeWithText("Resume").performScrollTo().performClick()
        assertEquals(listOf(ReleaseFiles("rf1", listOf("release.sh"))), resumed)
    }

    @Test fun `paused, in large type`() {
        show(font = 2f) { ProjectPage(ui(p(true, listOf(".github/workflows/release.yml", "release.sh"))), ProjectPageActions()) }
        rule.onNodeWithText("Resume").performScrollTo()
        shoot("paused-large")
    }

    @Test fun `offline the switch waits, and what went wrong is one line`() {
        show { ProjectPage(ui(p(true, listOf("release.sh")), AutoShipUi(notice = "Couldn\u2019t turn on auto ship: no connection."), offline = true), ProjectPageActions()) }
        rule.onNodeWithText("Auto ship").performScrollTo().assertIsNotEnabled(); gone("Resume")
        rule.onNodeWithText("Couldn\u2019t turn on auto ship: no connection.").assertExists()
    }

    @Test fun `not offered, there is no trace of it`() {
        show { ProjectPage(ui(p(true, listOf("release.sh")), auto = null), ProjectPageActions()) }
        gone("Auto ship"); gone("Resume"); gone("Auto ship is paused: release.sh changed")
    }

    @Test fun `the question before the first yes`() {
        var yes: String? = null
        show { AutoShipDialog(AutoShipAsk(ReleaseFiles("rf1")), { yes = it }, {}) }
        shoot("ask", dialog = true)
        rule.onNodeWithText("Turn on").performClick(); assertEquals("rf1", yes)
    }

    private fun changedAgain(shot: String) {
        var yes: String? = null
        show { AutoShipDialog(AutoShipAsk(ReleaseFiles("rf2", listOf("release.sh", "Makefile")), resume = true, changed = true), { yes = it }, {}) }
        shoot(shot, dialog = true)
        rule.onNodeWithText("Resume").performClick(); assertEquals("rf2", yes)
    }
    @Test fun `the question after a file changed`() = changedAgain("changed")
    /** A dialog is its own window: it takes the type size from the system, not from the content around it. */
    @Test fun `the question after a file changed, in large type`() { org.robolectric.RuntimeEnvironment.setFontScale(2f); changedAgain("changed-large") }

    @Test fun `the side menu says it in the project's line`() {
        show { Column(Modifier.padding(vertical = 8.dp)) { ProjectRow(p(true, listOf("release.sh")), false, at, java.time.LocalDate.now(), {}, {}) } }
        rule.onNodeWithContentDescription("Project Soda tracker, Auto ship paused").assertExists()
        shoot("menu-row")
    }

    @Test fun `the server's own sentence has Copy and Read aloud, and no Retry`() {
        var server by mutableStateOf(true)
        show { Box(Modifier.padding(16.dp)) { AssistantBlock(AssistantItem("a1", "Shipped 1.4.0. It is on GitHub.", server = server), onRetry = {}, last = true, lastRun = LastRun(42, 900, 214)) } }
        fun count(d: String) = rule.onAllNodes(androidx.compose.ui.test.hasContentDescription(d)).fetchSemanticsNodes().size
        assertEquals(0, count("Retry")); assertEquals(1, count("Copy")); assertEquals(1, count("Read aloud"))
        fun speed() = rule.onAllNodes(hasText("tok/s", substring = true)).fetchSemanticsNodes().size
        assertEquals("a model's speed is not the server's", 0, speed())
        shoot("server-sentence")
        rule.onNodeWithText("Shipped 1.4.0. It is on GitHub.").performTouchInput { longClick() }; rule.waitForIdle()
        gone("Retry"); rule.onNodeWithText("Copy").assertExists()
        server = false; rule.waitForIdle()
        assertEquals("a model's reply keeps it", 1, count("Retry")); assertEquals(1, speed())
    }
}
