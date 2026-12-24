package dev.dickey.hearth.screens

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.settings.DeletedChatsLogic
import dev.dickey.hearth.feature.settings.DeletedChatsPage
import dev.dickey.hearth.feature.settings.DeletedChatsRoute
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId

/** Settings, Deleted chats: what is there, when it was deleted, Restore. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi", application = Application::class)
class DeletedChatsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val host = FakePiHost()
    private lateinit var container: AppContainer
    private val at = 1_798_003_600_000L
    /** id to deleted at; null = not deleted. */
    private val rows = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile private var fail = 0
    private fun chat(id: String) = buildJsonObject { put("id", id); put("title", "Chat $id"); put("updatedAt", at); rows[id]?.let { put("deletedAt", it) } }
    private fun json(o: JsonObject, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(o.toString()).build()

    @Before fun setUp() {
        host.rest = { r ->
            val p = r.url.encodedPath
            when {
                r.headers["Upgrade"] != null -> null
                p == "/api/chats" -> {
                    asked += "list deleted=${r.url.queryParameter("deleted")} before=${r.url.queryParameter("before")}"
                    // Two to a page, and one that is not deleted, as a server that does not know the question would send.
                    val all = rows.entries.sortedByDescending { it.value }.map { it.key }; val from = r.url.queryParameter("before")?.toInt() ?: 0
                    if (fail > 0) json(buildJsonObject { put("message", "The server is resting.") }, fail) else json(buildJsonObject { put("chats", JsonArray(all.drop(from).take(2).map(::chat) + chat("open"))); if (from + 2 < all.size) put("nextBefore", "${from + 2}") })
                }
                p.endsWith("/restore") -> {
                    val id = p.split('/')[3]; asked += "restore $id"
                    if (fail > 0) json(buildJsonObject { put("message", "The server is resting.") }, fail) else { rows.remove(id); json(buildJsonObject { put("chat", chat(id)) }) }
                }
                else -> MockResponse.Builder().code(404).build()
            }
        }
        host.start(); listOf("a", "b", "c").forEachIndexed { i, id -> rows[id] = at - i * 86_400_000L }
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun onScreen(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun until(what: String, cond: () -> Boolean) = rule.waitUntil(what, 20_000) { rule.waitForIdle(); cond() }
    private fun open() = rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { DeletedChatsRoute(container) {} } }

    @Test fun `every deleted chat is listed, and Restore puts one back`() {
        open(); until("all pages") { listOf("Chat a", "Chat b", "Chat c").all(::onScreen) }
        assertEquals("one that is not deleted is not listed", false, onScreen("Chat open"))
        assertEquals(listOf("list deleted=1 before=null", "list deleted=1 before=2"), asked.toList())
        rule.onNode(hasContentDescription("Restore Chat b")).performClick()
        until("it is gone from here") { !onScreen("Chat b") }
        assertEquals("restore b", asked.last()); assertTrue(onScreen("Chat a"))
        assertTrue("and back in the side menu", container.chatIndex.chats.value.any { it.id == "b" })
    }

    @Test fun `a restore that fails leaves it here and says why, one that is gone leaves the list`() {
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        open(); until("the list") { onScreen("Chat a") }
        val job = container.scope.launch(kotlinx.coroutines.Dispatchers.Unconfined) { container.snacks.collect { said += it.text } }
        fail = 503; rule.onNode(hasContentDescription("Restore Chat a")).performClick()
        until("the sentence") { said.toList() == listOf("The server is resting.") }; assertTrue(onScreen("Chat a"))
        fail = 404; rule.onNode(hasContentDescription("Restore Chat a")).performClick()
        until("gone") { !onScreen("Chat a") }; assertEquals("That chat is no longer on the server", said.last()); job.cancel()
    }

    @Test fun `none, and a server that does not answer`() {
        rows.clear(); fail = 503; open(); until("the problem") { onScreen("The server is resting.") }
        fail = 0; rule.onNodeWithText("Try again").performClick(); until("none") { onScreen(DeletedChatsLogic.EMPTY) }
    }

    @Test fun `when it was deleted, in words`() {
        val today = LocalDate.of(2026, 12, 23); fun day(d: LocalDate) = DeletedChatsLogic.whenDeleted(d.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), today)
        assertEquals("Deleted today", day(today)); assertEquals("Deleted yesterday", day(today.minusDays(1))); assertEquals("Deleted Dec 3", day(today.minusDays(20)))
    }

    @Test fun `pictures`() {
        var theme by mutableStateOf(ThemeChoice.Dark); var scale by mutableStateOf(1f); var chats by mutableStateOf<List<ChatSummary>?>(emptyList())
        rule.setContent { CompositionLocalProvider(LocalDensity provides Density(3f, scale)) { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { DeletedChatsPage(chats, null, LocalDate.of(2026, 12, 23), {}, {}, {}) } } } }
        fun shoot(n: String) { rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/1.36.2/deleted-$n.png", RoborazziOptions()) }
        shoot("none-dark")
        chats = listOf("Dinner ideas for Friday", "A rather long name for a chat about the shed roof and its felt", "Seed order").mapIndexed { i, t -> ChatSummary("$i", t, deletedAt = at - i * 9 * 86_400_000L) }
        shoot("dark"); theme = ThemeChoice.Light; shoot("light"); theme = ThemeChoice.Dark; scale = 2f; shoot("large-dark")
    }
}
