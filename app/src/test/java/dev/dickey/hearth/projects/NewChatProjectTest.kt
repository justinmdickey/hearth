package dev.dickey.hearth.projects

import android.Manifest
import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatScreen
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.ShellActions
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.feature.projects.ProjectPickChip
import dev.dickey.hearth.feature.projects.ProjectPickContent
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.feature.shell.NewChatEmpty
import dev.dickey.hearth.model.CloneState
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.LocalHearthColors
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** New chat is a plain chat, and the empty one says which project it will be in. Through the real chat screen against the in-process fake server. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi", application = Application::class)
class NewChatProjectTest {
    @get:Rule val rule = createComposeRule()
    private val host = FakePiHost()
    private lateinit var container: AppContainer
    @Volatile private var active = "personal"
    private val made = CopyOnWriteArrayList<JsonObject>()
    /** Set: the server holds its answer to a new chat until this opens. */
    @Volatile private var hold: CountDownLatch? = null
    @Volatile private var refuse = false
    private fun json(o: String, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(o).build()

    @Before fun setUp() {
        host.projects.enabled = true; host.start(); host.acceptNext(6)
        val base = host.server.dispatcher
        host.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath
                return when {
                    request.headers["Upgrade"] != null -> base.dispatch(request)
                    p == "/api/chats" && request.method == "GET" -> json(buildJsonObject { put("chats", JsonArray(host.projects.chats.toList())); put("unreadCount", 0) }.toString())
                    p == "/api/chats" -> {
                        val b = parseObject(request.body!!.utf8())!!; made += b; hold?.await(20, TimeUnit.SECONDS)
                        if (refuse) json("""{"error":"busy","message":"Not now"}""", 503) else json(buildJsonObject { put("chat", host.projects.chat("n1", "New one", project = b.str("projectId") ?: b.str("project"))); put("draft", false) }.toString())
                    }
                    p == "/api/profiles/active" -> { active = parseObject(request.body!!.utf8())!!.str("id") ?: active; json("{}") }
                    p == "/api/profiles" -> json("""{"profiles":[{"id":"personal","name":"Personal","model":{"provider":"p","modelId":"plain-1"}},{"id":"work","name":"Work"}],"active":"$active"}""")
                    p.startsWith("/api/brain") || host.library.owns(request) || host.projects.owns(request) -> base.dispatch(request)
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        host.projects.project("shed", "Garden shed", lastWorkedAt = 1_798_003_000_000)
        host.projects.project("boat", "Boat", lastWorkedAt = 1_798_009_000_000)
        host.projects.project("old", "Old kite", archived = true)
        host.projects.project("late", "Still coming", state = "cloning")
        host.projects.chat("c1", "Roof felt", project = "shed"); host.session("c1", "Roof felt"); host.session("n1", "New one")
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        container = AppContainer(app, PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
    }
    @After fun tearDown() { hold?.countDown(); container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun open(chat: String?) {
        runBlocking { container.settings.setCurrentSession(chat); container.profiles.refresh(); container.projects.reload(); container.chatIndex.refresh() }
        container.client.connect(ServerConfig(host.address, host.token))
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { ChatScreen(container, ShellActions()) } }
        until { container.client.isConnected && container.sessions.current.value == chat }
    }
    private fun until(what: () -> Boolean) = rule.waitUntil(20_000) { what() }
    private val chipIs = SemanticsMatcher("the project chip") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Choose a project" }
    private fun chip() = rule.onNode(chipIs)
    private fun chips() = rule.onAllNodes(chipIs).fetchSemanticsNodes().size
    private fun says(name: String) = until { rule.onAllNodes(chipIs and hasText(name)).fetchSemanticsNodes().size == 1 }
    private fun box() = rule.onNode(hasSetTextAction())
    private fun newChat() = rule.onNodeWithContentDescription("New chat").performClick()
    private fun pick(name: String) {
        chip().performClick(); val row = hasText(name) and hasClickAction() and SemanticsMatcher("a choice") { it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Selected) }
        until { rule.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }; rule.onNode(row).performClick(); rule.waitForIdle()
    }
    private fun projectOf(b: JsonObject) = b.str("projectId") ?: b.str("project")

    @Test fun `New chat in a project chat is a plain chat, and the project it came from is one tap away`() {
        open("c1"); until { rule.onAllNodes(hasText("Garden shed")).fetchSemanticsNodes().isNotEmpty() }
        newChat(); until { container.sessions.current.value == null }
        says("No project"); assertNull(container.draftProjectNow()); assertEquals("shed", container.cameFrom.value)
        pick("Garden shed"); says("Garden shed")
        box().performTextInput("measure the roof"); rule.onNodeWithContentDescription("Send").performClick()
        until { container.sessions.current.value == "n1" }
        assertEquals(listOf("shed"), made.map(::projectOf)); until { chips() == 0 }
    }

    @Test fun `an empty project chat has a way out, and what was typed stays`() {
        open(null); runBlocking { container.newProjectChat("boat") }; says("Boat")
        box().performTextInput("half a thought"); newChat()
        says("No project"); box().assertTextContains("half a thought")
        rule.onNodeWithContentDescription("Send").performClick(); until { made.isNotEmpty() }
        assertNull("a plain chat", projectOf(made.single()))
    }

    @Test fun `changing the project touches nothing else`() {
        open(null); says("No project")
        val vm = dev.dickey.hearth.feature.chat.ChatViewModel(container, "")
        box().performTextInput("plan"); val n = container.sessions.blanks.value
        pick("Boat"); says("Boat"); box().assertTextContains("plan"); pick("No project"); says("No project"); box().assertTextContains("plan")
        assertEquals("the new chat is the same one", n, container.sessions.blanks.value)
        // What the box holds, the model and the effort that were picked: the same objects before and after.
        val model = dev.dickey.hearth.model.ModelRef("p", "picked"); vm.draftModel.value = model; vm.draftEffort.value = "high"; vm.text("words")
        val was = vm.composer.value; vm.pickProject("boat"); assertEquals("boat", container.draftProjectNow())
        assertEquals(was, vm.composer.value); assertEquals(model, vm.currentModel()); assertEquals("high", vm.currentEffort()); vm.retire()
    }

    @Test fun `the model is the project's own unless one was picked`() {
        host.projects.projects["boat"] = JsonObject(host.projects.projects["boat"]!! + ("model" to buildJsonObject { put("provider", "p"); put("modelId", "deep-2") }))
        open(null); val vm = dev.dickey.hearth.feature.chat.ChatViewModel(container, "")
        assertEquals("plain-1", vm.currentModel()?.modelId)
        vm.pickProject("boat"); assertEquals("deep-2", vm.currentModel()?.modelId)
        vm.pickProject("shed"); assertEquals("plain-1", vm.currentModel()?.modelId)
        vm.draftModel.value = dev.dickey.hearth.model.ModelRef("p", "picked"); vm.pickProject("boat"); assertEquals("picked", vm.currentModel()?.modelId); vm.retire()
    }

    @Test fun `another profile starts without a project`() {
        open(null); container.setDraftProject("boat"); says("Boat")
        runBlocking { container.profiles.switchTo("work") }
        assertNull(container.draftProjectNow()); until { container.draftProject.value == null }
    }

    @Test fun `the project cannot be changed while the first message is on its way`() {
        hold = CountDownLatch(1); open(null); container.setDraftProject("boat"); says("Boat")
        box().performTextInput("sand the hull"); rule.onNodeWithContentDescription("Send").performClick()
        until { made.size == 1 }; until { chips() == 0 }
        newChat(); rule.waitForIdle(); assertEquals("the button does nothing now", "boat", container.draftProjectNow())
        refuse = true; hold!!.countDown()
        // Refused: the words and the project are back.
        says("Boat"); until { runCatching { box().assertTextContains("sand the hull") }.isSuccess }
        refuse = false; pick("Garden shed"); rule.onNodeWithContentDescription("Send").performClick()
        until { made.size == 2 }; assertEquals(listOf("boat", "shed"), made.map(::projectOf))
    }

    @Test fun `no chip without projects`() {
        host.projects.projects.clear(); open(null); rule.waitForIdle(); assertEquals(0, chips())
    }
    @Test fun `no chip on a server without projects`() {
        host.projects.enabled = false; open(null); rule.waitForIdle(); assertEquals(0, chips())
    }

    @Test fun `the choices are the ones a chat can start in, the one you came from first`() {
        fun p(id: String, at: Long) = Project(id, "personal", id, lastWorkedAt = at)
        val all = listOf(p("a", 1), p("b", 3), p("c", 2), p("gone", 9).copy(archived = true), p("broken", 8).copy(clone = CloneState("failed", null, null, null)))
        assertEquals(listOf("b", "c", "a"), ProjectLogic.newChatChoices(all, null).map { it.id })
        assertEquals(listOf("a", "b", "c"), ProjectLogic.newChatChoices(all, "a").map { it.id })
        assertEquals("one that is gone is not offered", listOf("b", "c", "a"), ProjectLogic.newChatChoices(all, "gone").map { it.id })
        assertTrue(ProjectLogic.newChatChoices(emptyList(), "a").isEmpty())
    }

    // ---- pictures

    private val long = "The house on the hill, second floor and the attic above it"
    private fun look(name: String, large: Boolean, content: @androidx.compose.runtime.Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { val d = LocalDensity.current; HearthTheme(theme, AccentChoice.Gold) { CompositionLocalProvider(LocalDensity provides Density(d.density, if (large) 1.5f else 1f)) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { Box(if (large) Modifier.width(360.dp) else Modifier) { content() } } } } }
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/new-chat/$name-$n.png", RoborazziOptions()) }
    }
    private fun empty(name: String?) = @androidx.compose.runtime.Composable {
        ChatContent(null, ChatState(attached = true), 0L, ComposerState(dictationAvailable = true), ChatActions(header = ChatHeaderUi(title = name ?: "New chat", subtitle = if (name != null) "New chat" else null, canNew = name != null),
            modelName = "Opus", empty = { NewChatEmpty(emptyList(), null, {}, modifier = Modifier.fillMaxSize()) }, aboveComposer = { ProjectPickChip(name) {} }))
    }
    private fun sheet(vararg names: String, on: String?) = @androidx.compose.runtime.Composable {
        val s = Hearth.colors.onSheet(); CompositionLocalProvider(LocalHearthColors provides s) { Box(Modifier.background(s.background).padding(top = 24.dp)) { ProjectPickContent(names.map { Project(it, null, it) }, on) {} } }
    }
    @Test fun `picture - no project`() { look("chip-none", false, empty(null)); chip().assertHeightIsAtLeast(48.dp) }
    @Test fun `picture - in a project`() = look("chip-project", false, empty("Garden shed"))
    @Test fun `picture - long name, large type`() = look("chip-long", true, empty(long))
    @Test fun `picture - sheet`() { look("sheet", false, sheet("Garden shed", "Boat", "Kitchen", on = "Boat")); rule.onNode(hasText("Boat") and hasClickAction()).assertIsSelected() }
    @Test fun `picture - sheet, long name, large type`() = look("sheet-long", true, sheet(long, "Boat", on = long))
}
