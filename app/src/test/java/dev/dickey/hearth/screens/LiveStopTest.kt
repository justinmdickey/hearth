package dev.dickey.hearth.screens

import android.Manifest
import android.app.Application
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.feature.chat.ChatScreen
import dev.dickey.hearth.feature.chat.ShellActions
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import dev.dickey.hearth.voice.MicInput
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Live chat through the real screen, with a microphone that counts who listens: it starts once, and leaving it in any way ends it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi", application = Application::class)
class LiveStopTest {
    @get:Rule val rule = createComposeRule()
    private val host = FakePiHost()
    private lateinit var container: AppContainer
    private val made = AtomicInteger()
    private val mic = CountingMic()

    /** Hears nothing, and knows how many listen at this moment. */
    private class CountingMic : MicInput {
        val open = AtomicInteger(); val most = AtomicInteger()
        override suspend fun record(onLevel: (Float) -> Unit, stopWhen: (level: Float, nowMs: Long, startMs: Long) -> Boolean): ByteArray? {
            val n = open.incrementAndGet(); most.updateAndGet { maxOf(it, n) }
            try { awaitCancellation() } finally { open.decrementAndGet() }
        }
    }
    private fun json(o: String) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(o).build()

    @Before fun setUp() {
        host.projects.enabled = true; host.start(); host.acceptNext(6)
        val base = host.server.dispatcher
        host.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath
                return when {
                    request.headers["Upgrade"] != null -> base.dispatch(request)
                    p == "/api/chats" && request.method == "GET" -> json(buildJsonObject { put("chats", JsonArray(host.projects.chats.toList())); put("unreadCount", 0) }.toString())
                    p == "/api/chats" -> { val id = "n${made.incrementAndGet()}"; json(buildJsonObject { put("chat", host.projects.chat(id, "New chat")); put("draft", false) }.toString()) }
                    p == "/api/profiles" -> json("""{"profiles":[{"id":"personal","name":"Personal","model":{"provider":"p","modelId":"plain-1"}}],"active":"personal"}""")
                    host.library.owns(request) || host.projects.owns(request) -> base.dispatch(request)
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        (1..4).forEach { host.session("n$it", "New chat") }
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
        container = AppContainer(app, PlainSecretBox()); container.recorder = mic
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)); container.settings.setCurrentSession(null); container.settings.setStt(SttConfig("http://127.0.0.1:9")); container.settings.setTts(TtsConfig("http://127.0.0.1:9")); container.profiles.refresh(); container.chatIndex.refresh() }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun show() {
        container.client.connect(ServerConfig(host.address, host.token))
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { ChatScreen(container, ShellActions()) } }
        rule.waitUntil(20_000) { container.client.isConnected }
    }
    private fun goLive() {
        rule.onNodeWithContentDescription("Live").performClick()
        rule.waitUntil("it listens", 15_000) { mic.open.get() == 1 }
    }
    /** Long enough for a second chat or a second listener to turn up. */
    private fun settle() { repeat(40) { Thread.sleep(25); rule.waitForIdle() } }

    @Test fun `live from the new chat makes one chat with one listener`() {
        show(); goLive(); settle()
        assertEquals("chats made", 1, made.get()); assertEquals("listeners at once", 1, mic.most.get())
    }

    @Test fun `live from the home screen makes one chat with one listener`() {
        container.chatCommand.value = dev.dickey.hearth.widget.WidgetIntents.LIVE
        show(); rule.waitUntil("it listens", 15_000) { mic.open.get() == 1 }; settle()
        assertEquals("chats made", 1, made.get()); assertEquals("listeners at once", 1, mic.most.get())
    }

    @Test fun `going to another chat stops listening`() {
        show(); goLive(); settle()
        runBlocking { container.sessions.openChat("n4") }
        rule.waitUntil("nobody listens", 10_000) { mic.open.get() == 0 }; settle()
        assertEquals(0, mic.open.get()); assertEquals(false, container.liveOpen.value)
    }

    @Test fun `End stops listening for good`() {
        show(); goLive()
        rule.onNodeWithText("End").assertExists()
        rule.onNode(androidx.compose.ui.test.SemanticsMatcher("the End button") { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.label == "End" }).performClick()
        rule.waitUntil("nobody listens", 10_000) { mic.open.get() == 0 }; settle()
        assertEquals(0, mic.open.get())
    }

    @Test fun `End in the notification stops listening`() {
        show(); goLive()
        container.liveHold.end()
        rule.waitUntil("nobody listens", 10_000) { mic.open.get() == 0 }; settle()
        assertEquals(0, mic.open.get())
    }
}
