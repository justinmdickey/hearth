package dev.dickey.hearth.connectors

import android.app.Application
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.ProfileEngines
import dev.dickey.hearth.feature.chat.connectorsOf
import dev.dickey.hearth.feature.profiles.ClaudeAccountScreen
import dev.dickey.hearth.feature.profiles.ConnectorLogic
import dev.dickey.hearth.feature.profiles.ConnectorScreen
import dev.dickey.hearth.feature.profiles.ConnectorsScreen
import dev.dickey.hearth.feature.profiles.openInBrowser
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/** The connector pages with the app's own wiring over the in-process fake server: a switch, the way out to the browser and back. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi", application = Application::class)
class ConnectorRouteTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val host = FakePiHost()
    private val fake = host.projects.also { it.enabled = true }
    private lateinit var container: AppContainer
    private val opened = CopyOnWriteArrayList<String>()

    @Before fun setUp() {
        host.rest = { r -> if (r.headers["Upgrade"] != null || fake.owns(r)) null else MockResponse.Builder().code(404).build() }
        host.start(); host.acceptNext(3)
        fake.features["connectors"] = 1
        fake.connectors["work"] = mutableListOf(fake.connector("Example Mail", tools = listOf(fake.connectorTool("send_message", always = true))), fake.connector("Example Calendar", "needs_sign_in", message = "Sign in to Example Calendar on claude.ai."))
        fake.access["work"] = fake.accessOf("work", listOf(fake.provider("claude-code", "Claude", "claude", account = fake.account())))
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
        container.client.connect(ServerConfig(host.address, host.token))
        val end = System.currentTimeMillis() + 30_000
        while (!container.client.isConnected) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for the socket"); Thread.sleep(20) }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    /** Lets the main looper run too: a condition that only looks at a list would wait for a post that never comes. */
    private fun until(cond: () -> Boolean) = rule.waitUntil(30_000) { rule.waitForIdle(); cond() }
    private fun onScreen(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) = rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { content() } }
    private fun sent(what: String) = fake.requests.count { it == what }

    @Test fun `a switch on the list, off and on again`() {
        show { ConnectorsScreen(container, "work", {}) { _, _ -> } }
        until { onScreen("Example Mail") }
        val mail = { rule.onNodeWithContentDescription("Use Example Mail in this profile") }
        mail().assertIsOn().performClick(); until { fake.bodies.any { it.toString() == """{"on":false}""" } && onScreen("Off \u00b7 Set here") }
        until { container.connectors.state.value.getValue("work").moving.isEmpty() }   // a tap while the last one is on its way does nothing
        mail().assertIsOff().performClick(); until { fake.bodies.any { it.toString() == """{"on":true}""" } }
        until { runCatching { mail().assertIsOn() }.isSuccess }
    }

    @Test fun `the profile's main switch is off - one tap turns it on and shows the list`() {
        fake.connectorsOff["work"] = "account_connectors_off" to "The Claude account's connectors are switched off for the Work profile."
        show { ConnectorsScreen(container, "work", {}) { _, _ -> } }
        until { onScreen("Claude connectors are off in this profile.") }
        rule.onNodeWithText("Turn on").performClick()
        until { onScreen("Example Mail") }
        assertEquals(1, fake.bodies.count { it.toString() == """{"accountConnectors":true}""" })
    }

    @Test fun `connectors can be switched off for the profile again, without a question`() {
        show { ConnectorsScreen(container, "work", {}) { _, _ -> } }
        until { onScreen("Example Mail") }
        rule.onNodeWithText("Use connectors in this profile").performClick()
        until { onScreen("Claude connectors are off in this profile.") }
        assertFalse(onScreen("Example Mail")); assertFalse(onScreen("Use connectors in this profile")); assertEquals(1, fake.bodies.count { it.toString() == """{"accountConnectors":false}""" })
        until { container.connectors.state.value.getValue("work").let { it.useMoving == null && !it.loading } }   // the button waits for the server's word too
        rule.onNodeWithText("Turn on").performClick(); until { onScreen("Example Mail") }
    }

    @Test fun `Claude itself is off or signed out - the way to its page`() {
        fake.connectorsOff["work"] = "claude_off" to "Claude is switched off for the Work profile. Connectors only work in Claude chats."
        var went = ""
        show { ConnectorsScreen(container, "work", {}, { went = it }) { _, _ -> } }
        until { onScreen("Claude is switched off for the Work profile. Connectors only work in Claude chats.") }
        rule.onNodeWithText("Open Claude").performClick(); assertEquals("work", went)
    }

    @Test fun `back to the default from the connector's page, and an older server does not offer it`() {
        show { ConnectorScreen(container, "work", "Example_Mail", {}) }
        until { onScreen("Set here") }; assertFalse(onScreen(ConnectorLogic.FOLLOW))
        fake.features["connectorDefault"] = 1; fake.connectorsNew["work"] = "off"; runBlocking { container.projects.refresh() }
        until { onScreen(ConnectorLogic.FOLLOW) }; rule.onNodeWithText(ConnectorLogic.FOLLOW).performClick()
        until { onScreen("Follows the default") && !onScreen(ConnectorLogic.FOLLOW) }
        rule.onNodeWithText("Use in this profile").assertIsOff(); assertEquals(listOf("""{"followsDefault":true}"""), fake.bodies.map { it.toString() })
    }

    @Test fun `sign in opens the browser, and coming back checks by itself`() {
        show { ConnectorScreen(container, "work", "Example_Calendar", {}, open = { opened += it; true }) }
        until { onScreen("Sign in on claude.ai") }
        rule.onNodeWithText("Sign in on claude.ai").performClick()
        until { opened.isNotEmpty() }
        assertEquals(listOf("https://claude.ai/settings/connectors"), opened)
        val check = "POST /api/profiles/work/connectors/Example_Calendar/check"
        rule.waitForIdle(); assertEquals("nothing is checked while the person is away", 0, sent(check))
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED); rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        until { onScreen("Example Calendar is ready, with 9 tools.") }
        assertEquals(1, sent(check)); assertFalse(onScreen("Sign in on claude.ai"))
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED); rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED); rule.waitForIdle()
        assertEquals("only once", 1, sent(check))
    }

    @Test fun `a sign-in link somewhere else is not opened and says so`() {
        fake.signInUrl = "https://claude.ai.example.com/login"
        show { ConnectorScreen(container, "work", "Example_Calendar", {}, open = { opened += it; true }) }
        until { onScreen("Sign in on claude.ai") }
        rule.onNodeWithText("Sign in on claude.ai").performClick()
        until { onScreen(ConnectorLogic.NOT_OPENED) }; assertEquals(0, opened.size)
    }

    @Test fun `a permission is sent for the exact tool, both ways`() {
        show { ConnectorScreen(container, "work", "Example_Mail", {}) }
        until { onScreen("Always allow") }
        rule.onNodeWithText("Send message").performClick(); rule.onNodeWithText("Ask").performClick()
        until { fake.bodies.any { it.toString() == """{"tool":"send_message","allow":false}""" } }
        until { !onScreen("Always allow") && onScreen("Ask") }
        rule.onNodeWithText("Send message").performClick(); rule.onNodeWithText("Always allow").performClick()
        until { fake.bodies.any { it.toString() == """{"tool":"send_message","allow":true}""" } }
        until { onScreen("Always allow") && !onScreen("Ask") }
    }

    @Test fun `the server refuses a permission - its words show and the choice is as it was`() {
        fake.alwaysRefused = "Send message deletes things now, so it always asks."
        show { ConnectorScreen(container, "work", "Example_Mail", {}) }
        until { onScreen("Always allow") }
        rule.onNodeWithText("Send message").performClick(); rule.onNodeWithText("Ask").performClick()
        until { onScreen("Send message deletes things now, so it always asks.") }
        until { onScreen("Always allow") }
    }

    @Test fun `the browser is asked for by name of what it is, and only for claude_ai`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertFalse(openInBrowser(app, "https://example.com/")); assertNull(Shadows.shadowOf(app).nextStartedActivity)
        assertTrue(openInBrowser(app, "https://claude.ai/a"))
        val i = Shadows.shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, i.action); assertEquals("https://claude.ai/a", i.dataString); assertTrue("a browser, not an app that takes the link", i.selector!!.hasCategory(Intent.CATEGORY_BROWSABLE))
    }

    @Test fun `an older server shows nothing of connectors`() {
        fake.features.remove("connectors"); runBlocking { container.projects.refresh() }
        show { ClaudeAccountScreen(container, "work") {} }
        until { onScreen("ACCOUNT") }; assertFalse(onScreen("Connectors"))
    }

    @Test fun `the server says it can - the Claude page has the way in`() {
        runBlocking { container.projects.refresh() }
        show { ClaudeAccountScreen(container, "work") {} }
        until { onScreen("Connectors") }
    }

    @Test fun `a chat leads there only when Claude answers it and the server can`() {
        val claude = ModelRef(ProfileEngines.CLAUDE, "opus"); val can = ServerFeatures(connectors = true)
        assertEquals("work", connectorsOf(can, claude, "work"))
        assertNull(connectorsOf(ServerFeatures(), claude, "work")); assertNull(connectorsOf(can, ModelRef("llm-collective", "local"), "work")); assertNull(connectorsOf(can, null, "work")); assertNull(connectorsOf(can, claude, null))
    }
}
