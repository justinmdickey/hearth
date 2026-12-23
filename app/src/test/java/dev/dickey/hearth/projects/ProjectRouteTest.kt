package dev.dickey.hearth.projects

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.projects.ProjectRoute
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The project page with the app's own wiring, over the in-process fake server. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi", application = Application::class)
class ProjectRouteTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val host = FakePiHost()
    private val fake = host.projects.also { it.enabled = true }
    private lateinit var container: AppContainer
    private val opened = ArrayList<String>()

    @Before fun setUp() {
        host.start()
        host.acceptNext(3)
        fake.chats += buildJsonObject { put("id", "c1"); put("title", "One-page layout"); put("profile", "personal"); put("projectId", "p1"); put("updatedAt", 1_798_003_600_000) }
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
        container.client.connect(ServerConfig(host.address, host.token))
        val end = System.currentTimeMillis() + 30_000
        while (!container.client.isConnected) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for the socket"); Thread.sleep(20) }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun open() = rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { ProjectRoute(container, "p1", {}, { opened += it }, {}, {}) } }
    private fun until(cond: () -> Boolean) = rule.waitUntil(30_000) { cond() }
    private fun onScreen(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    @Test fun `Fix the checks is sent once, however often it is tapped before the chat is there`() {
        fake.project("p1", "Soda tracker", state = "needs_you", files = 5, checks = "failed"); fake.checksOf("p1", status = "failed", summary = "2 of 44 tests failed")
        open()
        until { onScreen("Fix the checks") }
        rule.onNodeWithText("Fix the checks").performScrollTo().performClick()
        assertNotNull(container.chatAsk.value)
        // The chat took it; the page is still sliding away.
        container.chatAsk.value = null
        rule.onNodeWithText("Fix the checks").performClick()
        assertNull(container.chatAsk.value)
        assertEquals(listOf("c1"), opened)
    }

    @Test fun `opening the page again reads the changes and the checks again`() {
        fake.project("p1", "Soda tracker", state = "ready_to_ship", files = 5, checks = "passed"); fake.checksOf("p1")
        // Known and read before: only opening the page can ask now.
        runBlocking { container.projects.reread("p1"); container.projectWork("p1").load() }
        Thread.sleep(500)
        fun asked(what: String) = fake.requests.count { it.startsWith("GET /api/projects/p1/$what") }
        val changes = asked("changes"); val checks = asked("checks")
        open()
        until { asked("changes") > changes && asked("checks") > checks }
    }

    @Test fun `a stop that did not work says so on the page`() {
        fake.project("p1", "Soda tracker", state = "working", files = 5, ship = fake.shipRun("s1", "1.4.0", "running", "Build the release" to "running"))
        fake.failNext("POST /api/projects/p1/ship/stop", 500, "failed", "The server could not stop it.")
        open()
        val stop = "Stop shipping after the current step."
        until { rule.onAllNodes(androidx.compose.ui.test.hasContentDescription(stop)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription(stop).performScrollTo().performClick()
        until { onScreen("The server could not stop it.") }
        rule.onNodeWithContentDescription(stop).assertIsEnabled()
    }
}
