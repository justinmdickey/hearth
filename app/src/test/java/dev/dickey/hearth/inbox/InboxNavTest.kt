package dev.dickey.hearth.inbox

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.HearthNav
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Inbox inside the app's own navigation and over a real socket: Back, and what is said of another profile's chats. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi", application = Application::class)
class InboxNavTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val fake = FakeInbox()
    private val host = FakePiHost()
    private lateinit var container: AppContainer

    @Before fun setUp() {
        host.rest = { r -> if (fake.owns(r)) fake.handle(r) else null }
        host.start()
        host.acceptNext(3)
        fake.items["personal"] = listOf(row(chat("c2", "Seed order", "personal", "unseen")))
        fake.items["work"] = emptyList()
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)); container.profiles.refresh(); container.reloadProfileScope() }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what"); Thread.sleep(20) }
    }
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle() }

    @Test fun `Back closes the drawer over the Inbox first, then leaves the Inbox`() {
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { HearthNav(container, mutableStateOf(null)) } }
        rule.waitForIdle()
        rule.onAllNodesWithContentDescription("Menu")[0].performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("drawer-inbox").performClick()
        rule.waitUntil(30_000) { rule.onAllNodesWithTag("inbox").fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
        rule.onAllNodesWithContentDescription("Menu")[0].performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("drawer-inbox").assertIsDisplayed()
        back()
        rule.onNodeWithTag("inbox").assertIsDisplayed()
        back()
        assertEquals("the second Back leaves it", 0, rule.onAllNodesWithTag("inbox").fetchSemanticsNodes().size)
    }

    @Test fun `a chat of Work is named and its marks are known while Personal is on screen`() {
        container.client.connect(ServerConfig(host.address, host.token))
        until("the socket") { container.client.isConnected }
        assertEquals(null, container.notifier.profileOf("w1"))
        host.push(buildJsonObject { put("v", 1); put("type", "chats.changed"); put("change", "updated"); put("chat", chat("w1", "Quarter numbers", "work", "needs_you", "failed")) })
        until("the name") { container.notifier.profileOf("w1") == "Work" }
        assertEquals("and it is in no list", emptyList<String>(), container.chatIndex.chats.value.filter { it.profileId == "work" }.map { it.id })
    }
}
