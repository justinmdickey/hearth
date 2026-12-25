package dev.dickey.hearth.screens

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.HearthNav
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.shell.ChatActionsContent
import dev.dickey.hearth.feature.shell.DELETE_CHAT_NOTE
import dev.dickey.hearth.feature.shell.OnSheet
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/** Deleting a chat asks first, from the side menu and from the chat's title. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi", application = Application::class)
class DeleteChatTest {
    @get:Rule val rule = createComposeRule()
    private fun onScreen(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    @Test fun `one tap on Delete deletes nothing, Cancel leaves, the second Delete deletes`() {
        var deleted = 0; var left = 0; var key by mutableStateOf("k1"); var theme by mutableStateOf(ThemeChoice.Dark); var scale by mutableStateOf(1f)
        rule.setContent { CompositionLocalProvider(LocalDensity provides Density(3f, scale)) { HearthTheme(theme, AccentChoice.Gold) { OnSheet { s -> Box(Modifier.fillMaxWidth().background(s).padding(top = 24.dp)) {
            ChatActionsContent(ChatSummary(key, "Dinner ideas for Friday"), null, {}, {}, { deleted++ }, { left++ })
        } } } } }
        rule.onNodeWithText("Delete…").performClick(); rule.waitForIdle()
        assertEquals(0, deleted); assertTrue(onScreen("Delete this chat?")); assertTrue(onScreen("Dinner ideas for Friday")); assertTrue(onScreen(DELETE_CHAT_NOTE))
        assertEquals("nothing else in this step", false, onScreen("Rename…"))
        for ((t, f, n) in listOf(Triple(ThemeChoice.Dark, 1f, "dark"), Triple(ThemeChoice.Light, 1f, "light"), Triple(ThemeChoice.Dark, 2f, "large-dark"))) { theme = t; scale = f; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/1.36.2/delete-chat-$n.png", RoborazziOptions()) }
        rule.onNodeWithText("Cancel").performClick(); assertEquals(0 to 1, deleted to left)
        rule.onNodeWithText("Delete").performClick(); assertEquals(1, deleted)
        key = "k2"; rule.waitForIdle(); assertTrue("another chat starts with its rows", onScreen("Rename…"))
    }

    @Test fun `from the side menu and from the title - asked first, then gone, with Undo - refused is said`() {
        val host = FakePiHost(); val asked = CopyOnWriteArrayList<String>(); var refuse = false
        val row = buildJsonObject { put("id", "c1"); put("title", "Dinner ideas"); put("profile", "personal"); put("updatedAt", 1_798_003_600_000) }
        host.rest = { r ->
            val p = r.url.encodedPath
            if (r.method == "DELETE" || p.endsWith("/restore")) asked += "${r.method} $p"
            when {
                refuse && r.method == "DELETE" -> MockResponse.Builder().code(409).addHeader("Content-Type", "application/json").body("""{"error":"busy","message":"The chat is running"}""").build()
                r.headers["Upgrade"] != null || p.startsWith("/api/brain") -> null
                p == "/api/chats" -> MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(buildJsonObject { put("chats", JsonArray(listOf(row))) }.toString()).build()
                p == "/api/chats/c1" || p == "/api/chats/c1/restore" -> MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(buildJsonObject { put("chat", row) }.toString()).build()
                else -> MockResponse.Builder().code(404).build()
            }
        }
        host.start(); host.acceptNext(6); host.session("c1", "Dinner ideas")
        val container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        fun until(what: String = "the screen", cond: () -> Boolean) = rule.waitUntil(what, 30_000) { rule.waitForIdle(); cond() }
        try {
            runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
            container.client.connect(ServerConfig(host.address, host.token)); until { container.client.isConnected }
            runBlocking { container.chatIndex.refresh(); container.sessions.openChat("c1") }
            rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { HearthNav(container, mutableStateOf(null)) } }
            val title = androidx.compose.ui.test.SemanticsMatcher("the chat's title") { it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsActions.OnClick) { null }?.label == "Chat actions" }
            until { container.sessions.current.value == "c1" && rule.onAllNodes(title).fetchSemanticsNodes().isNotEmpty() }
            rule.onNode(title).performClick(); until { onScreen("Delete…") }
            rule.onNodeWithText("Delete…").performClick(); until { onScreen("Delete this chat?") }
            assertEquals(emptyList<String>(), asked.toList()); assertEquals(listOf("c1"), container.chatIndex.chats.value.map { it.id })
            rule.onNodeWithText("Delete").performClick(); until { asked.toList() == listOf("DELETE /api/chats/c1") && onScreen("Undo") }
            rule.onNodeWithText("Undo").performClick(); until("Undo opens it again") { asked.size == 2 && container.chatIndex.chats.value.isNotEmpty() && container.sessions.current.value == "c1" }

            rule.onNode(androidx.compose.ui.test.hasContentDescription("Menu", substring = true)).performClick()
            val inMenu = hasText("Dinner ideas") and androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
            until { rule.onAllNodes(inMenu).fetchSemanticsNodes().isNotEmpty() }
            rule.onNode(inMenu).performTouchInput { longClick() }; until { onScreen("Delete…") }
            rule.onNodeWithText("Delete…").performClick(); until { onScreen("Delete this chat?") }
            rule.waitForIdle(); assertEquals(2, asked.size)
            rule.onNodeWithText("Delete").performClick(); until { asked.size == 3 && onScreen("Undo") }

            // The server refuses: one line says so, the chat stays in the list and stays open.
            until("the deleted chat is closed") { container.sessions.current.value == null }; until("Undo is gone") { !onScreen("Undo") }
            refuse = true; runBlocking { container.chatIndex.refresh() }
            // The side menu is still open: its row opens the chat and closes it.
            until { rule.onAllNodes(inMenu).fetchSemanticsNodes().isNotEmpty() }; rule.onNode(inMenu).performClick()
            until { container.sessions.current.value == "c1" && rule.onAllNodes(title).fetchSemanticsNodes().isNotEmpty() }
            rule.onNode(title).performClick(); until { onScreen("Delete…") }
            rule.onNodeWithText("Delete…").performClick(); until { onScreen("Delete this chat?") }
            rule.onNodeWithText("Delete").performClick(); until { onScreen("Couldn’t delete Dinner ideas") }
            assertEquals("c1", container.sessions.current.value); assertEquals(listOf("c1"), container.chatIndex.chats.value.map { it.id }); assertEquals(false, onScreen("Undo"))
            rule.onNode(androidx.compose.ui.test.hasContentDescription("Menu", substring = true)).performClick(); until { rule.onAllNodes(inMenu).fetchSemanticsNodes().isNotEmpty() && !onScreen("Couldn’t delete Dinner ideas") }
            rule.onNode(inMenu).performTouchInput { longClick() }; until { onScreen("Delete…") }
            rule.onNodeWithText("Delete…").performClick(); until { onScreen("Delete this chat?") }
            rule.onNodeWithText("Delete").performClick(); until { onScreen("Couldn’t delete Dinner ideas") }
            assertEquals("c1", container.sessions.current.value); assertEquals(5, asked.size)
        } finally { container.client.disconnect(); container.scope.cancel(); host.stop() }
    }

    /** A slow connection: the answer comes when the person is in another chat already. Undo is offered all the same, and that chat stays. */
    @Test fun `the answer comes after the chat was left - Undo is still offered`() {
        val host = FakePiHost(); val asked = CopyOnWriteArrayList<String>(); val answer = java.util.concurrent.CountDownLatch(1)
        fun row(id: String, title: String) = buildJsonObject { put("id", id); put("title", title); put("profile", "personal"); put("updatedAt", 1_798_003_600_000) }
        fun json(o: kotlinx.serialization.json.JsonObject) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(o.toString()).build()
        host.rest = { r ->
            val p = r.url.encodedPath
            if (r.method == "DELETE") { asked += "DELETE $p"; answer.await(20, java.util.concurrent.TimeUnit.SECONDS) } else if (p.endsWith("/restore")) asked += "${r.method} $p"
            when {
                r.headers["Upgrade"] != null || p.startsWith("/api/brain") -> null
                p == "/api/chats" -> json(buildJsonObject { put("chats", JsonArray(listOf(row("c1", "Dinner ideas"), row("c2", "Roof")))) })
                p.startsWith("/api/chats/c1") -> json(buildJsonObject { put("chat", row("c1", "Dinner ideas")) })
                else -> MockResponse.Builder().code(404).build()
            }
        }
        host.start(); host.acceptNext(6); host.session("c1", "Dinner ideas"); host.session("c2", "Roof")
        val container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        fun until(what: String = "the screen", cond: () -> Boolean) = rule.waitUntil(what, 30_000) { rule.waitForIdle(); cond() }
        try {
            runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
            container.client.connect(ServerConfig(host.address, host.token)); until { container.client.isConnected }
            runBlocking { container.chatIndex.refresh(); container.sessions.openChat("c1") }
            rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { HearthNav(container, mutableStateOf(null)) } }
            val title = androidx.compose.ui.test.SemanticsMatcher("the chat's title") { it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsActions.OnClick) { null }?.label == "Chat actions" }
            until { container.sessions.current.value == "c1" && rule.onAllNodes(title).fetchSemanticsNodes().isNotEmpty() }
            rule.onNode(title).performClick(); until { onScreen("Delete…") }
            rule.onNodeWithText("Delete…").performClick(); until { onScreen("Delete this chat?") }
            rule.onNodeWithText("Delete").performClick(); until { asked.isNotEmpty() }
            runBlocking { container.sessions.openChat("c2") }; until { container.sessions.open.value == "c2" }
            assertEquals("nothing is claimed before the server has answered", false, onScreen("Undo"))
            // In one CI run the line was not seen in 30 seconds, and nothing said why. Should it happen again, this tells where it was lost.
            val lines = CopyOnWriteArrayList<String>(); container.scope.launch(start = CoroutineStart.UNDISPATCHED) { container.snacks.collect { lines += it.text } }
            val clock = rule.mainClock.currentTime; answer.countDown()
            try { until { onScreen("Undo") } } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("no Undo: lines sent $lines, asked $asked, open ${container.sessions.current.value}, the screen's clock went on by ${rule.mainClock.currentTime - clock} ms", e)
            }
            assertEquals("c2", container.sessions.current.value)
            rule.onNodeWithText("Undo").performClick(); until { asked.size == 2 }
            assertEquals("DELETE /api/chats/c1", asked[0]); assertTrue(asked[1].endsWith("/api/chats/c1/restore")); assertEquals("c2", container.sessions.current.value)
        } finally { answer.countDown(); container.client.disconnect(); container.scope.cancel(); host.stop() }
    }

    /** Two chats, c1 open, and a server whose answer to Undo waits for [body] to let it go. A real server's push may put the row back before that. */
    private fun undoOnItsWay(body: (container: AppContainer, let: () -> Unit, until: (String, () -> Boolean) -> Unit) -> Unit) {
        val host = FakePiHost(); val answer = java.util.concurrent.CountDownLatch(1); val deleted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>(); val asked = CopyOnWriteArrayList<String>()
        fun row(id: String, title: String) = buildJsonObject { put("id", id); put("title", title); put("profile", "personal"); put("updatedAt", 1_798_003_600_000) }
        val rows = listOf(row("c1", "Dinner ideas"), row("c2", "Roof"))
        fun json(o: kotlinx.serialization.json.JsonObject) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(o.toString()).build()
        host.rest = { r ->
            val p = r.url.encodedPath
            when {
                r.headers["Upgrade"] != null || p.startsWith("/api/brain") -> null
                p == "/api/chats" -> json(buildJsonObject { put("chats", JsonArray(rows.filter { it["id"].toString().trim('"') !in deleted })) })
                r.method == "DELETE" -> { deleted += p.substringAfterLast('/'); json(buildJsonObject { put("chat", rows[0]) }) }
                p == "/api/chats/c1/restore" -> { deleted -= "c1"; asked += "restore"; answer.await(20, java.util.concurrent.TimeUnit.SECONDS); json(buildJsonObject { put("chat", rows[0]) }) }
                else -> MockResponse.Builder().code(404).build()
            }
        }
        host.start(); host.acceptNext(6); host.session("c1", "Dinner ideas"); host.session("c2", "Roof")
        val container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        fun until(what: String, cond: () -> Boolean) = rule.waitUntil(what, 30_000) { rule.waitForIdle(); cond() }
        try {
            runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
            container.client.connect(ServerConfig(host.address, host.token)); until("connected") { container.client.isConnected }
            runBlocking { container.chatIndex.refresh(); container.sessions.openChat("c1") }; until("c1 is open") { container.sessions.current.value == "c1" }
            rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { dev.dickey.hearth.feature.shell.SnackLayer(container.snacks) } }
            rule.waitForIdle(); container.deleteChat("c1", "Dinner ideas", reopen = true); until("Undo") { onScreen("Undo") }
            assertEquals(null, container.sessions.current.value)
            rule.onNodeWithText("Undo").performClick(); until("the server was asked") { asked.isNotEmpty() }
            body(container, { answer.countDown() }, ::until)
        } finally { answer.countDown(); container.client.disconnect(); container.scope.cancel(); host.stop() }
    }

    @Test fun `Undo brings the chat back to the list, but does not take the person out of the chat they opened since`() = undoOnItsWay { c, let, until ->
        runBlocking { c.sessions.openChat("c2") }; until("c2 is open") { c.sessions.current.value == "c2" }
        let(); until("c1 is listed") { c.chatIndex.chats.value.any { it.id == "c1" } }
        // What Undo does after the answer is done when this has run through the same queue.
        Thread.sleep(300); assertEquals("c2", c.sessions.current.value)
    }

    @Test fun `a chat deleted again while its Undo is on its way does not open`() = undoOnItsWay { c, let, until ->
        runBlocking { c.chatIndex.refresh() }; assertTrue(c.chatIndex.chats.value.any { it.id == "c1" })
        c.deleteChat("c1", "Dinner ideas", reopen = false); until("deleted again") { onScreen("Undo") && c.chatIndex.chats.value.none { it.id == "c1" } }
        let(); Thread.sleep(300); assertEquals(null, c.sessions.current.value)
    }

    @Test fun `after Undo the next line shows at once`() {
        val snacks = kotlinx.coroutines.flow.MutableSharedFlow<dev.dickey.hearth.feature.shell.Snack>(extraBufferCapacity = 8); var undone = 0
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { dev.dickey.hearth.feature.shell.SnackLayer(snacks) } }
        rule.waitForIdle(); snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack("Deleted one", undo = { undone++ })); rule.mainClock.advanceTimeBy(100); rule.waitForIdle()
        rule.onNodeWithText("Undo").performClick(); rule.waitForIdle(); assertEquals(1, undone); assertEquals(false, onScreen("Deleted one"))
        snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack("Deleted two", undo = {})); snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack("Pinned"))
        rule.mainClock.advanceTimeBy(200); rule.waitForIdle(); assertTrue(onScreen("Deleted two"))
        // A line nobody touches keeps its five seconds, and the next one waits for it.
        rule.mainClock.advanceTimeBy(4_500); rule.waitForIdle(); assertTrue(onScreen("Deleted two")); assertEquals(false, onScreen("Pinned"))
        rule.mainClock.advanceTimeBy(500); rule.waitForIdle(); assertTrue(onScreen("Pinned"))
    }
}
