package dev.dickey.hearth.projects

import android.Manifest
import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.ProfileEngines
import dev.dickey.hearth.feature.Release115SlashTest
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatEngine
import dev.dickey.hearth.feature.chat.ChatScreen
import dev.dickey.hearth.feature.chat.ChatViewModel
import dev.dickey.hearth.feature.chat.OwnModelLogic
import dev.dickey.hearth.feature.chat.ShellActions
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import java.util.concurrent.CopyOnWriteArrayList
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A Claude Code chat that answers with a model of the person's own provider and goes back to Claude, in one session. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi", application = Application::class)
class OwnModelsTest {
    @get:Rule val rule = createComposeRule()
    private val host = FakePiHost()
    private lateinit var container: AppContainer
    private val created = CopyOnWriteArrayList<JsonObject>()
    private val claude = ProfileEngines.CLAUDE
    private val mine = ModelRef("my-models", "opus")

    /** The own model has the id of a Claude alias on purpose: they are never the same model. */
    private fun models() = parseObject(Release115SlashTest.fixture("models-own-in-claude.json"))!!
    private fun json(o: JsonObject) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(o.toString()).build()
    private fun stats(ref: ModelRef, name: String) = parseObject("""{"model":{"provider":"${ref.provider}","modelId":"${ref.modelId}","name":"$name"},"thinkingLevel":"high","rateLimit":{"status":"allowed_warning","rateLimitType":"seven_day","utilization":0.92}}""")!!
    private fun entry(id: String, n: Int, role: String, text: String, by: String = "") =
        parseObject("""{"type":"message","id":"$id","message":{"role":"$role","timestamp":${1798003000000 + n},$by"content":[{"type":"text","text":"$text"}]}}""")!!

    @Before fun setUp() {
        host.projects.enabled = true
        host.projects.features["claudeOwnModels"] = 1; host.projects.features["connectors"] = 1
        host.projects.inClaudeChats += "my-models"
        host.start(); host.acceptNext(6)
        val base = host.server.dispatcher
        host.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath
                return when {
                    request.headers["Upgrade"] != null -> base.dispatch(request)
                    p == "/api/chats" && request.method == "GET" -> json(buildJsonObject { put("chats", JsonArray(host.projects.chats.toList())); put("unreadCount", 0) })
                    p == "/api/chats" -> { created += parseObject(request.body!!.utf8())!!; json(buildJsonObject { put("chat", host.projects.chat("n1", "New", engine = claude)) }) }
                    p == "/api/profiles" -> json(parseObject("""{"profiles":[{"id":"personal","name":"Personal","engine":"claude-code","thinking":"high"}],"active":"personal"}""")!!)
                    p == "/api/models" -> json(models())
                    p.startsWith("/api/brain") || host.library.owns(request) || host.projects.owns(request) -> base.dispatch(request)
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        host.session("c1", "Trip notes")
        host.entries["c1"] = mutableListOf(entry("e1", 1, "user", "Plan the trip"), entry("e2", 2, "assistant", "Here is the plan.", """"provider":"claude-code","model":"claude-opus-5-6","""))
        host.projects.chat("c1", "Trip notes", engine = claude)
        host.statsExtra = stats(ModelRef(claude, "opus"), "Opus")
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        container = AppContainer(app, PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)); container.settings.setCurrentSession("c1") }
    }

    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun open(vararg first: String) {
        runBlocking { container.projects.reload(); container.profiles.refresh(); container.chatIndex.refresh() }
        container.client.connect(ServerConfig(host.address, host.token))
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { ChatScreen(container, ShellActions()) } }
        first.forEach(::see)
    }
    private fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun see(text: String) = rule.waitUntil(20_000) { shown(text) }
    private fun gone(text: String) = rule.waitUntil(20_000) { !shown(text) }
    private fun label(l: String) = SemanticsMatcher("can be clicked to: $l") { it.config.getOrNull(SemanticsActions.OnClick)?.label == l }
    private fun tap(l: String) { rule.waitUntil(20_000) { rule.onAllNodes(label(l)).fetchSemanticsNodes().isNotEmpty() }; rule.onAllNodes(label(l))[0].performClick() }

    @Test fun `an own model answers in the same session, without what only Claude has, and Claude gets it back`() {
        open("Here is the plan.", "Weekly limit 92%")
        host.statsExtra = stats(mine, "Magnum 7B")
        tap("Change model"); tap("Use Magnum 7B")
        see("same chat, same files")
        assertEquals("c1", host.projects.chats.first { it.str("id") == "c1" }.str("sessionId"))
        assertFalse("no handoff", shown("Handoff"))
        assertFalse("the profile's default stays a Claude model", shown("Make default"))
        gone("Weekly limit")
        val vm = ChatViewModel(container, "c1")
        rule.waitUntil(20_000) { vm.controller.state.value.model == mine }
        assertEquals("still a Claude chat", claude, vm.engine()); assertTrue(vm.controller.claude())
        assertNull("no effort to choose", vm.effortLabel())
        assertEquals("the own model's name, not the alias's", "Magnum 7B", vm.listedRow(mine)?.name)
        host.statsExtra = stats(ModelRef(claude, "opus"), "Opus")
        runBlocking { assertTrue(vm.pickModel(ModelInfo("opus", "Opus", claude, null))) }
        assertEquals("High", vm.effortLabel()); assertFalse(vm.ownAnswers())
        vm.retire()
    }

    @Test fun `connectors stay in the menu with one line that says they are off`() {
        host.statsExtra = stats(mine, "Magnum 7B")
        open("Here is the plan.", "Magnum 7B")
        rule.onNodeWithContentDescription("Add").performClick()
        see("Connectors"); see(OwnModelLogic.CONNECTORS_OFF)
    }

    @Test fun `each answer names the model that wrote it once an own one took a turn`() {
        host.entries["c1"]!! += listOf(entry("e3", 3, "user", "And the food?"), entry("e4", 4, "assistant", "Soup.", """"provider":"my-models","model":"opus","""))
        open("Soup.", "Opus 5.6")
        see("Magnum 7B")
    }

    @Test fun `a chat only Claude answered says nothing about it`() {
        val c = AssistantItem("a", "One", model = ModelRef(claude, "claude-opus-5-6")); val o = AssistantItem("c", "Two", model = mine)
        assertTrue(OwnModelLogic.authors(listOf(UserItem("u", "x"), c)).isEmpty())
        assertEquals("the last text of a turn", mapOf("c" to mine), OwnModelLogic.authors(listOf(UserItem("u", "x"), c, o)))
    }

    @Test fun `a new chat with an own model starts on Claude Code and sends no effort`() {
        runBlocking { container.projects.reload(); container.profiles.refresh() }
        val vm = ChatViewModel(container, "")
        runBlocking { vm.loadPickerModels() }
        vm.pickEffort("max")
        val all = vm.allowedModels()!!
        runBlocking { vm.pickModel(all.first { it.id == "far" }) }
        assertEquals("not a provider for Claude chats", ProfileEngines.HEARTH, vm.engine())
        runBlocking { vm.pickModel(all.first { it.ref == mine }) }
        assertEquals(claude, vm.engine()); assertTrue(vm.ownAnswers()); assertTrue(vm.effortLevels().isEmpty())
        vm.startChat("hello")
        rule.waitUntil(20_000) { created.isNotEmpty() }
        assertEquals("my-models", created[0].obj("model")?.str("provider")); assertEquals(JsonPrimitive(true), created[0]["perChatModel"])
        assertFalse("effort: ${created[0]}", "max" in created[0].toString())
        vm.retire()
    }

    @Test fun `the chat's engine decides, and only on a server that can do it`() {
        assertEquals(false, ChatEngine.durable("my-models", claude, ownModels = true))
        assertEquals(true, ChatEngine.durable("my-models", ProfileEngines.HEARTH, ownModels = true))
        assertEquals("Claude just picked, the list not told yet", false, ChatEngine.durable(claude, ProfileEngines.HEARTH, ownModels = true))
        assertEquals("as before", true, ChatEngine.durable("my-models", claude, ownModels = false))
        assertFalse(OwnModelLogic.answers(false, claude, mine)); assertFalse(OwnModelLogic.answers(true, ProfileEngines.HEARTH, mine))
    }

    @Test fun `the model command looks among the models that keep the chat first`() {
        val far = ModelInfo("magnum-far", "Magnum Far", "elsewhere", null); val near = ModelInfo("opus", "Magnum 7B", "my-models", null, inClaudeChat = true)
        val listed = listOf(ModelInfo("opus", "Opus", claude, null))
        assertEquals(near, dev.dickey.hearth.feature.chat.ModelLogic.resolve("magnum 7b", OwnModelLogic.staying(true, claude, listed, listOf(far, near)), claude))
        assertEquals(listed, OwnModelLogic.staying(true, claude, listed, listOf(far, near.copy(usable = false))))
    }
}
