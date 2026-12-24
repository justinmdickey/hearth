package dev.dickey.hearth.projects

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.projects.ProjectRoute
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.str
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The auto ship switch on the project page, with the app's own wiring over the in-process fake server. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi", application = Application::class)
class AutoShipRouteTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val host = FakePiHost()
    private val fake = host.projects.also { it.enabled = true }
    private lateinit var container: AppContainer

    @Before fun setUp() {
        host.rest = { r -> if (r.headers["Upgrade"] != null || fake.owns(r)) null else MockResponse.Builder().code(404).build() }
        host.start(); host.acceptNext(3)
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
        container.client.connect(ServerConfig(host.address, host.token))
        val end = System.currentTimeMillis() + 30_000
        while (!container.client.isConnected) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for the socket"); Thread.sleep(20) }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun until(cond: () -> Boolean) = rule.waitUntil(30_000) { rule.waitForIdle(); cond() }
    private fun onScreen(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun yeses() = fake.bodies.filter { it.bool("autoShip") == true }.map { it.str("releaseFiles") }
    private fun open(feature: Boolean = true, on: Boolean = false, changed: List<String> = emptyList()) {
        if (feature) fake.features["shipChat"] = 1
        fake.project("p1", "Soda tracker", files = 5, checks = "passed", agentsLines = 12); fake.checksOf("p1")
        fake.autoShip("p1", on, "rf1", changed)
        runBlocking { container.projects.refresh() }
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { ProjectRoute(container, "p1", {}, {}, {}, {}) } }
        // The changes and the checks too: they come a moment later and move what is under them, the switch included.
        until { onScreen("WHERE IT LIVES") && !container.projectWork("p1").state.value.loading }; rule.waitForIdle()
    }

    @Test fun `off, asked, on, and off again`() {
        open()
        rule.onNodeWithText("Auto ship").performScrollTo().assertIsOff().performClick()
        rule.onNodeWithText("Turn on auto ship?").assertExists()
        assertEquals("nothing is sent by asking", emptyList<String?>(), yeses())
        rule.onNodeWithText("Turn on").performClick()
        // The switch shows the answer a moment before it takes the next tap.
        until { runCatching { rule.onNodeWithText("Auto ship").assertIsOn().assertIsEnabled() }.isSuccess }
        assertEquals(listOf("rf1"), yeses())
        rule.onNodeWithText("Auto ship").performClick()
        until { runCatching { rule.onNodeWithText("Auto ship").assertIsOff() }.isSuccess }
        assertEquals(false, onScreen("Turn on auto ship?"))
    }

    @Test fun `Cancel leaves it off`() {
        open()
        rule.onNodeWithText("Auto ship").performScrollTo().performClick(); rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Auto ship").assertIsOff(); assertEquals(0, fake.bodies.count { it.containsKey("autoShip") })
    }

    @Test fun `paused - Resume says yes to what was on the page, and a newer change asks again`() {
        open(on = true, changed = listOf("release.sh"))
        rule.onNodeWithText("Auto ship").performScrollTo().assertIsOn()
        rule.onNodeWithText("Auto ship is paused: release.sh changed").assertExists()
        // Changed again on the server; the page has not heard of it.
        fake.autoShip("p1", true, "rf2", listOf("release.sh", "Makefile"))
        rule.onNodeWithText("Resume").performScrollTo().performClick()
        until { onScreen("Resume auto ship?") }
        rule.onNodeWithText("release.sh and Makefile changed since you looked. Read what changed before you say yes.").assertExists()
        rule.onAllNodes(hasText("Resume")).let { it[it.fetchSemanticsNodes().lastIndex] }.performClick()
        until { yeses() == listOf("rf1", "rf2") }
        until { !onScreen("Resume") }
        rule.onNodeWithText("Auto ship").assertIsOn()
    }

    @Test fun `an older server has no switch`() {
        open(feature = false, on = true, changed = listOf("release.sh"))
        assertEquals(false, onScreen("Auto ship")); assertEquals(false, onScreen("Resume")); assertEquals(false, onScreen("Auto ship is paused: release.sh changed"))
    }
}
