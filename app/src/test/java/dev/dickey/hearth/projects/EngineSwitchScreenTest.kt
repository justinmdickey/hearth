package dev.dickey.hearth.projects

import android.Manifest
import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.chat.ChatScreen
import dev.dickey.hearth.feature.chat.ChatSeats
import dev.dickey.hearth.feature.chat.ChatViewModel
import dev.dickey.hearth.feature.chat.ShellActions
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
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

/**
 * Projects, finishing: a real engine switch, driven through the real chat screen with the app's own wiring against the
 * in-process fake server. The screen lets go of the old session, listens to the new one, and keeps what was typed.
 * Invented data.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// A plain Application: the real one would build its own container beside the one under test, on the same files.
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi", application = Application::class)
class EngineSwitchScreenTest {
    @get:Rule val rule = createComposeRule()
    private val host = FakePiHost()
    private lateinit var container: AppContainer
    /** What `/api/models` answers: every model with whether this profile may use it. */
    @Volatile private var opusUsable = true
    private fun models() = buildJsonArray {
        add(buildJsonObject { put("id", "opus"); put("name", "Opus"); put("provider", "claude-code"); put("contextWindow", 200000); put("engine", "claude-code"); put("usable", opusUsable); if (!opusUsable) put("reasonCode", "off_for_profile") })
        add(buildJsonObject { put("id", "sonnet"); put("name", "Sonnet"); put("provider", "claude-code"); put("contextWindow", 200000); put("engine", "claude-code"); put("usable", true) })
        add(buildJsonObject { put("id", "qwen4-35b"); put("name", "Qwen4 35B"); put("provider", "llm-collective"); put("contextWindow", 128000); put("engine", "durable"); put("usable", true) })
    }
    private fun json(o: JsonObject) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(o.toString()).build()

    private fun entry(id: String, role: String, text: String) =
        parseObject("""{"type":"message","id":"$id","message":{"role":"$role","timestamp":1798003000000,"content":[{"type":"text","text":"$text"}]}}""")!!
    private fun model(provider: String, id: String, name: String) = buildJsonObject { put("model", buildJsonObject { put("provider", provider); put("modelId", id); put("name", name) }) }

    @Before fun setUp() {
        host.projects.enabled = true
        host.start()
        // The fake answers the socket and its own routes; here it also lists the chats and the models, and says 404 to the rest like an older server would.
        host.acceptNext(6)   // queued on the fake's own dispatcher, before it is wrapped
        val base = host.server.dispatcher
        host.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath
                return when {
                    request.headers["Upgrade"] != null -> base.dispatch(request)
                    p == "/api/chats" && request.method == "GET" -> json(buildJsonObject { put("chats", JsonArray(host.projects.chats.toList())); put("unreadCount", 0) })
                    p == "/api/models" -> json(buildJsonObject { put("models", models()) })
                    p.startsWith("/api/brain") || host.library.owns(request) || host.projects.owns(request) -> base.dispatch(request)
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        host.session("c1", "Trip notes")
        host.entries["c1"] = mutableListOf(entry("e1", "user", "Plan the trip"), entry("e2", "assistant", "Here is the plan from Claude."))
        host.projects.chat("c1", "Trip notes", engine = "claude-code")
        host.statsExtra = model("claude-code", "opus", "Opus")
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        container = AppContainer(app, PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)); container.settings.setCurrentSession("c1") }
    }

    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun open() {
        runBlocking { container.projects.reload() }
        assertTrue("the fake server offers a model per chat", container.projects.state.value.features.perChatModel)
        container.client.connect(ServerConfig(host.address, host.token))
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { ChatScreen(container, ShellActions()) } }
        see("Here is the plan from Claude.")
    }

    private fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun see(text: String) = rule.waitUntil(20_000) { shown(text) }
    private fun until(what: () -> Boolean) = rule.waitUntil(20_000) { what() }
    private fun clickLabel(l: String) = SemanticsMatcher("can be clicked to: $l") { it.config.getOrNull(SemanticsActions.OnClick)?.label == l }
    private fun box() = rule.onNode(hasSetTextAction())
    private fun prompts(session: String) = host.requestsOfType("pi.command").filter { it.str("sessionId") == session && it.obj("command")?.str("type") == "prompt" }.mapNotNull { it.obj("command")?.str("message") }
    private fun attaches(session: String) = host.requestsOfType("sessions.attach").count { it.str("sessionId") == session }
    private fun changed(chat: JsonObject) = host.push(buildJsonObject { put("v", 1); put("type", "chats.changed"); put("change", "updated"); put("chatId", chat.str("id")); put("chat", chat) })

    @Test fun `picking a model of the other engine moves the screen to the new session and keeps what was typed`() {
        open()
        box().performTextInput("half a thought")
        // The server will run the chat in this session next.
        host.entries["c1-s1"] = mutableListOf(entry("n1", "assistant", "Carrying on with Qwen."))
        host.statsExtra = model("llm-collective", "qwen4-35b", "Qwen4 35B")
        until { rule.onAllNodes(clickLabel("Change model")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(clickLabel("Change model")).performClick()
        until { rule.onAllNodes(clickLabel("Use Qwen4 35B")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(clickLabel("Use Qwen4 35B")).performClick()
        see("Carrying on with Qwen.")
        assertEquals("c1-s1", host.projects.chats.first { it.str("id") == "c1" }.str("sessionId"))
        assertTrue("the screen listens to the new session", attaches("c1-s1") >= 1)
        until { container.sessions.open.value == "c1-s1" }
        until { rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1 }
        box().assertTextContains("half a thought")
        // What is sent now goes to the new session, once.
        rule.onNodeWithContentDescription("Send").performClick()
        until { prompts("c1-s1").isNotEmpty() }
        assertEquals(listOf("half a thought"), prompts("c1-s1")); assertTrue(prompts("c1").isEmpty())
    }

    @Test fun `another model of the same engine stays in the same session and says so in one line`() {
        open()
        box().performTextInput("still here")
        until { rule.onAllNodes(clickLabel("Change model")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(clickLabel("Change model")).performClick()
        until { rule.onAllNodes(clickLabel("Use Sonnet")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(clickLabel("Use Sonnet")).performClick()
        until { rule.onAllNodes(hasText("Now with Sonnet", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(rule.onAllNodes(hasText("same chat, same files", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertEquals("c1", host.projects.chats.first { it.str("id") == "c1" }.str("sessionId"))
        assertEquals("c1", container.sessions.open.value)
        // The picker stays open (it offers to make the model the default); the words typed are still in the box behind it.
        assertTrue(shown("still here"))
    }

    private fun promptIds(session: String) = host.requestsOfType("pi.command").filter { it.str("sessionId") == session && it.obj("command")?.str("type") == "prompt" }.mapNotNull { it.obj("command")?.str("id") }

    @Test fun `a message the server did not take is sent again under the same id, and the next message under a new one`() {
        open()
        host.refusePrompts.set(1)
        box().performTextInput("water the plants")
        rule.onNodeWithContentDescription("Send").performClick()
        until { promptIds("c1").size == 1 }
        // Refused: the words are back in the box, nothing is lost.
        until { runCatching { box().assertTextContains("water the plants") }.isSuccess }
        rule.onNodeWithContentDescription("Send").performClick()
        until { promptIds("c1").size == 2 }
        assertEquals("the same message, the same id: a first copy that did arrive is not run twice", promptIds("c1")[0], promptIds("c1")[1])
        assertEquals(listOf("water the plants", "water the plants"), prompts("c1"))
        // Taken now. The same words typed again are a new message.
        until { runCatching { box().assertTextContains("") }.isSuccess && container.sessions.open.value == "c1" }
        rule.waitForIdle()
        box().performTextInput("water the plants")
        rule.onNodeWithContentDescription("Send").performClick()
        until { promptIds("c1").size == 3 }
        assertTrue("a new message has a new id", promptIds("c1")[2] != promptIds("c1")[0])
    }

    /** The box as drawn, without the "Message" hint. */
    private fun typed() = box().fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.EditableText)?.text

    @Test fun `a refusal that comes after the box was emptied puts the words back where they can be seen`() {
        open()
        host.refusePrompts.set(1); host.refuseDelayMs = 1_500
        box().performTextInput("water the plants")
        rule.onNodeWithContentDescription("Send").performClick()
        until { typed() == "" }
        until { typed() == "water the plants" }
    }

    @Test fun `what was typed while a refused message was on its way is kept under it`() {
        open()
        host.refusePrompts.set(1); host.refuseDelayMs = 1_500
        box().performTextInput("water the plants")
        rule.onNodeWithContentDescription("Send").performClick()
        until { typed() == "" }
        box().performTextInput("and the ferns")
        until { typed() == "water the plants\n\nand the ferns" }
    }

    @Test fun `a switch made on another device while typing here is followed, and late news about the old session is not`() {
        open()
        box().performTextInput("typing while it moves")
        host.entries["c1-x9"] = mutableListOf(entry("n1", "assistant", "Now answering from the other engine."))
        host.statsExtra = model("llm-collective", "qwen4-35b", "Qwen4 35B")
        val moved = host.projects.chat("c1", "Trip notes", engine = "durable", sessionId = "c1-x9")
        val stale = JsonObject(moved + mapOf("sessionId" to JsonPrimitive("c1"), "engine" to JsonPrimitive("claude-code"), "engineSwitches" to JsonPrimitive(0), "title" to JsonPrimitive("Renamed elsewhere")))
        changed(moved)
        see("Now answering from the other engine.")
        until { container.sessions.open.value == "c1-x9" }
        box().assertTextContains("typing while it moves")
        // News sent before the switch arrives after it: the new title is taken, the chat stays where it is.
        changed(stale)
        until { container.chatIndex.chats.value.firstOrNull { it.id == "c1" }?.title == "Renamed elsewhere" }
        rule.waitForIdle()
        assertEquals("c1-x9", container.chatIndex.chats.value.first { it.id == "c1" }.sessionId)
        assertEquals("c1-x9", container.sessions.open.value)
        assertTrue(shown("Now answering from the other engine."))
        box().assertTextContains("typing while it moves")
        rule.onNodeWithContentDescription("Send").performClick()
        until { prompts("c1-x9").isNotEmpty() }
        assertEquals(listOf("typing while it moves"), prompts("c1-x9")); assertTrue(prompts("c1").isEmpty())
    }

    @Test fun `nothing is sent while the chat's model is switched off - the text stays and the reason shows`() {
        opusUsable = false
        open()
        see("Claude is switched off for this profile. Pick another model to carry on.")
        box().performTextInput("do not lose me")
        rule.onNodeWithContentDescription("Send").performClick()
        see(ChatSeats.NOT_SENT)
        box().assertTextContains("do not lose me")
        assertTrue("nothing went to the server", prompts("c1").isEmpty())
        // Switched back on: the same text goes out.
        opusUsable = true
        runBlocking { container.profiles.loadAllowed(null, "c1") }
        until { !shown("Claude is switched off for this profile.") }
        rule.onNodeWithContentDescription("Send").performClick()
        until { prompts("c1").isNotEmpty() }
        assertEquals(listOf("do not lose me"), prompts("c1"))
    }

    @Test fun `what was typed and what waits to be sent come back after the app was closed`() {
        // No connection: a message typed now waits.
        val first = ChatViewModel(container, "c7")
        first.text("typed offline"); first.send()
        assertEquals(listOf("typed offline"), first.composer.value.outbox)
        first.text("and half a thought")
        rule.waitUntil(20_000) { container.composerDisk.load("c7").text == "and half a thought" && container.sendLedger.all().map { it.text } == listOf("typed offline") }
        // The app is closed and opened: a new screen for the same chat, nothing in memory.
        first.retire(); container.composerCarry.clear()
        val again = ChatViewModel(container, "c7")
        assertEquals("and half a thought", again.composer.value.text)
        assertEquals(listOf("typed offline"), again.composer.value.outbox)
        again.retire()
    }

    @Test fun `a web request gives up on a silent server after half a minute, and the socket never does`() {
        assertEquals(30_000, container.web.readTimeoutMillis); assertEquals(0, container.web.pingIntervalMillis)
        assertEquals("the socket stays open for hours", 0, container.http.readTimeoutMillis)
    }
}
