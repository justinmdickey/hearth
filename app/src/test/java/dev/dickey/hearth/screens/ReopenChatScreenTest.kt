package dev.dickey.hearth.screens

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.HearthNav
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Another chat and back: the app knows again which chat is on screen. Invented data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi", application = Application::class)
class ReopenChatScreenTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `to another chat, to a new one, and back`() {
        val host = FakePiHost(); host.rest = { r -> if (r.headers["Upgrade"] != null) null else MockResponse.Builder().code(404).build() }
        host.session("c1", "Dinner ideas"); host.session("c2", "Roof"); host.start(); host.acceptNext(4)
        val container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        fun until(cond: () -> Boolean) = rule.waitUntil(30_000) { rule.waitForIdle(); cond() }
        fun go(id: String) { runBlocking { container.sessions.openChat(id) }; until { container.sessions.current.value == id && container.sessions.open.value == id } }
        try {
            runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
            container.client.connect(ServerConfig(host.address, host.token)); until { container.client.isConnected }
            runBlocking { container.sessions.openChat("c1") }
            rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { HearthNav(container, mutableStateOf(null)) } }
            go("c1"); go("c2"); go("c1")
            runBlocking { container.sessions.blank() }; until { container.sessions.open.value == null }
            go("c1")
            assertEquals("no chat was let go of on the way", 0, host.requestsOfType("sessions.detach").size)
        } finally { container.client.disconnect(); container.scope.cancel(); host.stop() }
    }
}
