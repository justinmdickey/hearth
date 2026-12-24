package dev.dickey.hearth.screens

import android.Manifest
import android.app.Application
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.chat.ChatScreen
import dev.dickey.hearth.feature.chat.ShellActions
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The first answer of a new chat, through the real screen: the chat gets its id, then its name, and the answer ends as Hearth's own engine ends it. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi", application = Application::class)
class NewChatAnswerTest {
    @get:Rule val rule = createComposeRule()
    private val host = FakePiHost()
    private lateinit var container: AppContainer
    private val head = "It is the classic base of a"
    private val answer = "$head soup: carrot, celery and onion."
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
                    p == "/api/chats" -> json(buildJsonObject { put("chat", host.projects.chat("n1", "New chat")); put("draft", false) }.toString())
                    p == "/api/profiles" -> json("""{"profiles":[{"id":"personal","name":"Personal","model":{"provider":"p","modelId":"plain-1"}}],"active":"personal"}""")
                    host.library.owns(request) || host.projects.owns(request) -> base.dispatch(request)
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        host.session("n1", "New chat")
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        container = AppContainer(app, PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)); container.settings.setCurrentSession(null); container.profiles.refresh(); container.chatIndex.refresh() }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun texts() = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
    private fun ev(o: String) = host.pushEvent("n1", parseObject(o)!!)
    private fun said(t: String) = """{"role":"assistant","timestamp":1798003000900,"stopReason":"stop","content":[{"type":"text","text":"$t"}]}"""
    /** Real time for the socket, a frame of the test's clock with each step of it. */
    private fun frames(n: Int) = repeat(n) { Thread.sleep(8); rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() }

    @Test fun `the first answer of a new chat is whole when it has ended`() {
        container.client.connect(ServerConfig(host.address, host.token))
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { ChatScreen(container, ShellActions()) } }
        rule.waitUntil(20_000) { container.client.isConnected }
        rule.onNode(hasSetTextAction()).performTextInput("What is this?"); rule.onNodeWithContentDescription("Send").performClick()
        rule.waitUntil("the new chat is open", 10_000) { container.sessions.current.value == "n1" }
        rule.waitUntil("the chat is attached", 10_000) { host.requestsOfType("sessions.attach").any { it.str("sessionId") == "n1" } }
        ev("""{"type":"entry_appended","entry":{"type":"message","id":"e8","message":{"role":"user","timestamp":1798003000100,"content":[{"type":"text","text":"What is this?"}]}}}""")
        rule.waitUntil("the question is there", 10_000) { "What is this?" in texts() }
        rule.mainClock.autoAdvance = false; frames(30)
        ev("""{"type":"agent_start"}"""); ev("""{"type":"message_start","message":${said(head)}}"""); frames(12)
        assertTrue(texts().toString(), texts().any { it.startsWith("It is") })
        ev("""{"type":"entry_appended","entry":{"type":"message","id":"e9","message":${said(answer)}}}"""); frames(3)
        host.projects.chats.replaceAll { if (it.str("id") == "n1") kotlinx.serialization.json.JsonObject(it + ("title" to kotlinx.serialization.json.JsonPrimitive("Soup base"))) else it }
        runBlocking { container.chatIndex.refresh() }
        ev("""{"type":"message_start","message":${said(answer)}}"""); frames(3)
        ev("""{"type":"message_end","message":${said(answer)}}"""); ev("""{"type":"agent_settled"}"""); frames(42)
        assertEquals(texts().toString(), 1, texts().count { it == answer })
    }
}
