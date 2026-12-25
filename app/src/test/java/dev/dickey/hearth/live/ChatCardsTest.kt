package dev.dickey.hearth.live

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.ChatCardsRepository
import dev.dickey.hearth.data.KeptSaid
import dev.dickey.hearth.data.LayoutRepository
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatItem
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.UiBlock
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.home.LayoutChange
import dev.dickey.hearth.feature.live.ChatCard
import dev.dickey.hearth.feature.live.ChatCardMenu
import dev.dickey.hearth.feature.live.ChatCardsLogic
import dev.dickey.hearth.feature.live.ChatCardsUi
import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.feature.live.LiveReason
import dev.dickey.hearth.feature.live.LiveState
import dev.dickey.hearth.feature.live.MadeCard
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.ZoneId

/** docs/fixtures/chat-cards.json: made up, from the contract's cases. The desktop app is tested against the same file. */
internal val chatCards: JsonObject by lazy { parseObject((File("../docs/fixtures/chat-cards.json").takeIf { it.exists() } ?: File("docs/fixtures/chat-cards.json")).readText())!! }
internal const val DISK = "wgt_0000000000000001"
internal const val FERN = "wgt_0000000000000002"
private fun answer(k: String) = chatCards.obj("answers")!!.str(k)!!
private fun text(e: Any?) = (e as JsonPrimitive).content

/** The live cards inside an answer: whose block it is, its words, and what is copied. */
class ChatCardsTest {
    private val f = chatCards
    private val zone = ZoneId.of(f.str("zone")!!)
    private fun cards(o: JsonObject = f.obj("cards")!!) = o.arr("cards")!!.mapNotNull { ChatCardsLogic.card(it as JsonObject) }.associateBy { it.id }
    private fun state(k: String) = ChatCardsLogic.card(f.obj("states")!!.obj(k)!!)

    @Test fun `a card is what the server sent of it, and a deleted one is none`() {
        val all = cards(); assertEquals(listOf(DISK, FERN), all.keys.toList())
        assertEquals(listOf(true to true, true to false), all.values.map { it.home to it.page })
        assertEquals("the line for older apps is not drawn", listOf("stat", "chart"), all[DISK]!!.ui.root.kids.map { it.type })
        assertNull(state("removed")); assertTrue(cards(f.obj("none")!!).isEmpty())
        assertTrue(ServerFeatures.of(f.obj("features")).chatCards); assertFalse(ServerFeatures.of(parseObject("""{"widgets":1,"layout":2}""")).chatCards)
    }

    @Test fun `the words under a card`() {
        for (l in f.arr("lines")!!.map { it as JsonObject }) {
            val live = LiveLogic.live(JsonObject(l + ("id" to JsonPrimitive("w"))))!!
            val line = ChatCardsLogic.line(live, f.long("now")!!, l.bool("connected")!!)
            assertEquals(l.str("words") to l.bool("warns"), line.words to line.warns)
            assertEquals(l.str("words"), l.str("why"), LiveLogic.why(live)); assertEquals(l.str("words"), l.bool("rests"), LiveLogic.rests(live))
        }
    }

    @Test fun `a block names its card`() {
        for ((k, want) in f.obj("ids")!!) {
            assertEquals(k, (want as JsonArray).map(::text), Markdown.parse(answer(k)).filterIsInstance<UiBlock>().mapNotNull(ChatCardsLogic::idOf))
            assertEquals(k, want.isNotEmpty(), ChatCardsLogic.any(listOf(AssistantItem("a", answer(k)))) && k != "plain")
        }
    }

    @Test fun `what is copied has the values of now, their time and no id`() {
        assertEquals(f.str("copied"), ChatCardsLogic.shown(answer("one"), cards(), zone))
        for (k in listOf("unknown", "plain", "forgot")) assertEquals(k, answer(k), ChatCardsLogic.shown(answer(k), cards(), zone))
        assertEquals("without cards it is the text", answer("two"), ChatCardsLogic.shown(answer("two"), emptyMap(), zone))
        val folded = "`````details More\n${answer("one")}\n`````\nend"
        assertEquals("`````details More\n${f.str("copied")}\n`````\nend", ChatCardsLogic.shown(folded, cards(), zone))
        val open = answer("one").substringBefore("\n```\n"); assertEquals("not finished", open, ChatCardsLogic.shown(open, cards(), zone))
    }

    private fun step(n: Int, id: String? = DISK, title: String = if (id == FERN) "Fern" else "Disk use") = StepItem("t:$n", StepKind.Tool, "live_card", status = StepStatus.Done, card = id?.let { MadeCard(it, title) })
    private fun loose(vararg items: ChatItem, running: Boolean = false, stale: Boolean = false) =
        ChatLogic.rows(Transcript(items = items.toList(), running = running), null, stale = stale).filterIsInstance<Row.LiveCard>().map { it.made.id to it.key }

    @Test fun `a card that was not pasted stands once under its last step`() {
        val u = UserItem("u:1", "Show my disk"); val forgot = AssistantItem("a:1", answer("forgot"), stop = "stop"); val pasted = AssistantItem("a:1", answer("one"), stop = "stop")
        assertEquals(listOf(DISK to "live:$DISK:t:2"), loose(u, step(1), step(2), forgot))
        assertEquals(emptyList<Any>(), loose(u, step(1), pasted)); assertEquals("said only in words", 1, loose(u, step(1), AssistantItem("a:1", "It is \"live\": $DISK", stop = "stop")).size)
        assertEquals("a block of another card", listOf(DISK to "live:$DISK:t:1"), loose(u, step(1), AssistantItem("a:1", answer("unknown"), stop = "stop")))
        assertEquals("pasted in another turn", 1, loose(u, step(1), forgot, UserItem("u:2", "And?"), AssistantItem("a:2", answer("one"), stop = "stop")).size)
        assertEquals("it may still come", 0, loose(u, step(1), running = true).size); assertEquals(0, loose(u, step(1), stale = true).size); assertEquals(1, loose(u, step(1), forgot, stale = true).size)
        assertEquals(2, loose(u, step(1), step(2, FERN), forgot).size)
        val rows = ChatLogic.rows(Transcript(items = listOf(u, step(1), forgot)), null); assertEquals(rows.indexOfFirst { it is Row.Working } + 1, rows.indexOfFirst { it is Row.LiveCard })
    }

    @Test fun `a card made again in the same turn is not a forgotten one`() {
        val u = UserItem("u:1", "Show my disk"); val forgot = AssistantItem("a:1", answer("forgot"), stop = "stop"); val pasted = AssistantItem("a:1", answer("one"), stop = "stop")
        assertEquals("the later one is in the answer", 0, loose(u, step(1, FERN, " disk  USE"), step(2), pasted).size)
        assertEquals("one of two that were both forgotten", listOf(DISK to "live:$DISK:t:2"), loose(u, step(1, FERN, "Disk use"), step(2), forgot))
        assertEquals("another one has no successor", listOf(FERN to "live:$FERN:t:1"), loose(u, step(1, FERN), step(2), pasted))
        assertEquals("an earlier one is none", listOf(FERN to "live:$FERN:t:2"), loose(u, step(1), step(2, FERN, "Disk use"), pasted))
        assertEquals("no title says nothing", 1, loose(u, step(1, FERN, ""), step(2, DISK, ""), pasted).size)
        assertEquals("made in another turn", 1, loose(u, step(1, FERN, "Disk use"), forgot, UserItem("u:2", "And?"), step(2), AssistantItem("a:2", answer("one"), stop = "stop")).size)
        val old = state("old")!!; val off = old.copy(live = old.live!!.copy(reason = LiveReason.Replaced))
        assertTrue(ChatCardsLogic.replaced(MadeCard(DISK, "x"), mapOf(DISK to off))); assertFalse(ChatCardsLogic.replaced(MadeCard(DISK, "x"), mapOf(DISK to old))); assertFalse(ChatCardsLogic.replaced(MadeCard(DISK, "x"), emptyMap()))
        assertEquals(LiveReason.Replaced, LiveLogic.reason("replaced", LiveState.Off, "x"))
    }

    @Test fun `a short note with a card in it is never folded away among the steps`() {
        val note = AssistantItem("a:1", "```ui X\n{\"type\":\"stack\",\"live\":\"$DISK\",\"children\":[{\"type\":\"text\",\"text\":\"41\"},{\"type\":\"text\",\"text\":\"then\"}]}\n```", stop = "toolUse")
        assertEquals(emptySet<String>(), ChatLogic.folded(listOf(UserItem("u:1", "x"), step(1, null), note, step(2, null), AssistantItem("a:2", "Done", stop = "stop"))))
    }

    @Test fun `the tool's result names the card, and one that failed does not`() {
        assertEquals(MadeCard(DISK, "Disk use"), ChatCardsLogic.made(f.obj("details"))); assertNull(ChatCardsLogic.made(parseObject("""{"kind":"page","id":"x"}""")))
        fun end(error: Boolean) = TranscriptReducer.applyEvent(Transcript(), parseObject("""{"type":"tool_execution_end","toolCallId":"1","toolName":"live_card","isError":$error,"result":{"content":[],"details":${f.obj("details")}}}""")!!)
        assertEquals(DISK, (end(false).items.single() as StepItem).card?.id); assertNull((end(true).items.single() as StepItem).card)
    }

    @Test fun `the list names the chat of a card`() {
        val w = LiveLogic.list(JsonObject(mapOf("widgets" to JsonArray(listOf(f.obj("widget")!!))))).single(); val r = f.obj("row")!!
        assertEquals(listOf(r.str("title"), r.str("about"), r.str("line"), r.bool("rests")), listOf(w.name, w.about, LiveLogic.line(w.live, f.long("now")!!, true, w.rests).words, w.rests))
        assertEquals("This chat is deleted", LiveLogic.refused(ProjectsException("This chat is deleted.", 409, "conflict")))
    }

    // ---- the calls

    private class Server : ProjectsApi(OkHttpClient(), { null }) {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var now = chatCards.obj("cards")!!
        @Volatile var kept = chatCards.obj("kept")!!
        @Volatile var no: ProjectsException? = null
        @Volatile var hold: CompletableDeferred<Unit>? = null
        private suspend fun call(c: String) { calls += c; no?.let { throw it }; hold?.let { hold = null; it.await() } }
        override suspend fun chatCards(chat: String): JsonObject { val a = now; call("get $chat"); return a }
        override suspend fun lookAtChat(chat: String) = call("look $chat")
        override suspend fun keepCard(chat: String, id: String, place: String): JsonObject { call("keep $id $place"); return kept }
    }
    private val server = Server()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 16)
    private val link = MutableStateFlow<LinkState>(LinkState.Connected)
    private var time = 5_000L
    private val said = java.util.concurrent.CopyOnWriteArrayList<KeptSaid>()
    private val repo = ChatCardsRepository(server, frames, link, scope, { time }) { said += it }
    @After fun end() = scope.cancel()
    private fun event(k: String, change: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap()) = JsonObject(f.obj("events")!!.obj(k)!! + change).let { runBlocking { frames.emit(Frame(it.str("type")!!, null, null, it)) } }
    private fun wait(what: String, cond: () -> Boolean) = runBlocking { eventually(what = what, cond = cond) }
    private fun here() = repo.state.value["42"]

    @Test fun `an event may come first, a new reading replaces the card, and a deleted one goes`() = runBlocking {
        event("card"); wait("the card") { here()?.all?.keys == setOf(DISK) }; assertFalse(here()!!.loaded)
        repo.load("42"); assertEquals(setOf(DISK, FERN), here()!!.all.keys); assertTrue(here()!!.loaded); assertEquals("personal", here()!!.profile)
        event("card", mapOf("card" to f.obj("states")!!.obj("failed")!!)); wait("the reading") { here()!!.all[DISK]!!.live!!.error != null }
        event("card", mapOf("card" to f.obj("states")!!.obj("removed")!!)); wait("it is gone") { here()!!.all.keys == setOf(FERN) }
    }

    @Test fun `an answer that was overtaken by an event is asked for again`() = runBlocking {
        val gate = CompletableDeferred<Unit>(); server.hold = gate; server.now = f.obj("none")!!
        val load = async(Dispatchers.Default) { repo.load("42") }; wait("the call") { server.calls.size == 1 }
        server.now = f.obj("cards")!!; event("card"); wait("the event") { here() != null }; gate.complete(Unit); load.await()
        assertEquals(2, server.calls.size); assertEquals(2, here()!!.all.size)
    }

    @Test fun `somebody looks - read when opened and after nobody did, said once a minute, and read again on another connection`() = runBlocking {
        assertEquals(60_000L, repo.look("42")); time += 20_000; assertEquals(40_000L, repo.look("42")); time += 40_000; repo.look("42")
        assertEquals(listOf("get 42", "look 42"), server.calls.toList())
        time += 130_000; repo.look("42"); assertEquals("get 42", server.calls.last()); repo.look("43"); assertEquals("get 43", server.calls.last())
        link.value = LinkState.Reconnecting(1); kotlinx.coroutines.delay(100); link.value = LinkState.Connected; repo.look("42"); assertEquals("get 42", server.calls.last())
        server.no = ProjectsException("no"); time += 60_000; repo.look("42"); server.no = null; repo.look("42"); assertEquals("it did not get through", "get 42", server.calls.last())
        server.no = ProjectsException("off", 404, "not_found"); repo.load("42"); assertNull(here())
    }

    private fun keep(page: Boolean = false, project: String? = null) = runBlocking { repo.keep("42", DISK, page, project).join() }

    @Test fun `kept at once it has Undo, and a no is said in the server's words`() = runBlocking {
        repo.load("42"); keep(); keep(page = true, project = "prj_1"); keep(page = true)
        server.no = ProjectsException(f.obj("refused")!!.str("message")!!, 409, "conflict"); keep(); server.no = ProjectsException("no"); keep()
        assertEquals(listOf(KeptSaid("Kept on Home", LayoutChange("personal", 5, 4, "")), KeptSaid("Kept on this project\u2019s page", LayoutChange("personal", 5, 4, "", "prj_1")), KeptSaid("Kept on this project\u2019s page"),
            KeptSaid("Home has this card already"), KeptSaid(LayoutRepository.OFFLINE)), said.toList())
        event("kept"); kotlinx.coroutines.delay(100); assertEquals("nobody here asked", 5, said.size)
        // The server says whose page it is, also where the app did not know.
        server.no = null; server.kept = JsonObject(f.obj("kept")!! + mapOf("place" to JsonPrimitive("page"), "projectId" to JsonPrimitive("prj_2"))); keep(page = true)
        assertEquals(KeptSaid("Kept on this project\u2019s page", LayoutChange("personal", 5, 4, "", "prj_2")), said.last())
    }

    @Test fun `a card that needs an approval says so, and then how it ended`() = runBlocking {
        repo.load("42"); server.kept = f.obj("asking")!!; keep(); assertEquals(ChatCardsLogic.ASKING, said.last().words)
        server.no = ProjectsException("This card is being kept already.", 409, "conflict"); keep(); assertEquals("This card is being kept already", said.last().words); server.no = null
        event("kept", mapOf("place" to JsonPrimitive("page"))); kotlinx.coroutines.delay(50); assertEquals(2, said.size)
        event("not_kept"); wait("the end") { said.size == 3 }; assertEquals("The card was not kept, because it was not approved", said.last().words)
        keep(); event("kept"); wait("the end") { said.size == 5 }; assertEquals(KeptSaid("Kept on Home", LayoutChange("personal", 5, 4, "")), said.last())
        // The end may overtake the answer to the tap.
        val gate = CompletableDeferred<Unit>(); server.hold = gate; val tap = repo.keep("42", DISK, false, null); wait("the call") { server.calls.last().startsWith("keep") && server.hold == null }
        event("kept"); kotlinx.coroutines.delay(100); assertEquals(5, said.size); gate.complete(Unit); tap.join(); assertEquals(6, said.size); assertEquals("Kept on Home", said.last().words)
    }
}

/** The cards in the chat itself: where they stand, that nothing moves around them, and pictures. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class ChatCardsScreenTest {
    @get:Rule val rule = createComposeRule()
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var big by mutableStateOf(1f)
    private var ui by mutableStateOf<ChatCardsUi?>(null)
    private var items by mutableStateOf<List<ChatItem>>(emptyList())
    private var spoken = ArrayList<String>()
    private fun show(content: @Composable () -> Unit) = rule.setContent {
        val d = LocalDensity.current
        HearthTheme(theme, AccentChoice.Gold) { CompositionLocalProvider(LocalDensity provides Density(d.density, big)) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
    }
    private fun chat() = show { ChatContent(null, ChatState(attached = true, transcript = Transcript(items = items)), 0L, ComposerState(), ChatActions(cards = ui, onSpeak = { _, t -> spoken += t })) }
    private fun save(name: String) = rule.onRoot().captureRoboImage("../docs/screenshots/chat-cards/$name.png", RoborazziOptions())
    private fun shoot(name: String) {
        theme = ThemeChoice.Dark; rule.waitForIdle(); save("$name-dark"); theme = ThemeChoice.Light; rule.waitForIdle(); save("$name-light")
        theme = ThemeChoice.Dark; big = 1.6f; rule.waitForIdle(); save("$name-large"); big = 1f; rule.waitForIdle()
    }
    /** The card of the file as if it had been read [ago] ms ago by this machine's clock. */
    private fun card(o: JsonObject, ago: Long): ChatCard = ChatCardsLogic.card(o)!!.let { it.copy(live = it.live?.copy(at = System.currentTimeMillis() - ago)) }
    private fun state(k: String, ago: Long = 330_000) = card(chatCards.obj("states")!!.obj(k)!!, ago)
    private fun ok(n: Int, ago: Long = 1000) = card(chatCards.obj("cards")!!.arr("cards")!![n] as JsonObject, ago)
    private fun of(vararg c: ChatCard) = ChatCardsUi(c.associateBy { it.id })
    private fun user(n: Int, t: String) = UserItem("u:${1764600000000 + n * 10}", t)
    private fun says(n: Int, t: String) = AssistantItem("a:${1764600000000 + n * 10 + 1}:0", t, stop = "stop")
    private fun top(text: String) = rule.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().first().positionInRoot.y
    private fun there(text: String) = rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    @Test fun `the card stands in the place of its block, and falls back to it`() {
        items = listOf(user(1, "Show me my disk"), says(1, answer("one"))); chat()
        assertTrue("without the feature: as written", there("As of Dec 25")); shoot("written")
        ui = ChatCardsUi(loaded = false); rule.waitForIdle(); assertTrue("while it loads", there("As of Dec 25"))
        ui = of(ok(0)); rule.waitForIdle(); assertFalse(there("As of Dec 25")); assertTrue(there("Updated just now")); assertTrue(there("47")); shoot("now")
        ui = ChatCardsUi(); rule.waitForIdle(); assertTrue("deleted: as written", there("As of Dec 25")); assertFalse(there("Updated just now"))
    }

    @Test fun `two cards in one answer, one of them unknown`() {
        items = listOf(user(1, "Disk and fern?"), says(1, answer("two"))); ui = of(ok(0), ok(1, 330_000)); chat()
        assertEquals(2, rule.onAllNodes(hasTestTag("live-line")).fetchSemanticsNodes().size); shoot("two")
        ui = of(ok(1)); rule.waitForIdle(); assertEquals(1, rule.onAllNodes(hasTestTag("live-line")).fetchSemanticsNodes().size); assertTrue(there("As of Dec 25"))
    }

    @Test fun `every state has its words`() {
        items = listOf(user(1, "Show me my disk"), says(1, answer("one"))); chat()
        for ((k, ago, words) in listOf(Triple("old", 8 * 86_400_000L, "Updated 8 days ago \u00b7 Updating"), Triple("failed", 330_000L, "The command failed (exit 3)"), Triple("retired", 330_000L, "Switched off \u00b7 Newer live cards took its place"),
            Triple("off", 330_000L, "Switched off"), Triple("archived", 330_000L, "Archived \u00b7 Updated 5 min ago"))) { ui = of(state(k, ago)); rule.waitForIdle(); assertTrue(k, there(words)); shoot("state-$k") }
        ui = of(ok(0, 330_000)).copy(connected = false); rule.waitForIdle(); assertTrue(there("Not connected \u00b7 Updated 5 min ago")); shoot("state-offline")
        ui = of(ok(0)).copy(reading = setOf(DISK)); rule.waitForIdle(); assertTrue(there(LiveLogic.REFRESHING))
    }

    @Test fun `one that was not pasted stands under the work`() {
        items = listOf(user(1, "Show me my disk"), StepItem("t:1", StepKind.Tool, "live_card", status = StepStatus.Done, card = MadeCard(DISK, "Disk use")), says(1, answer("forgot"))); chat()
        assertFalse(there("Disk use")); ui = ChatCardsUi(loaded = false); rule.waitForIdle(); assertTrue(there("Disk use")); assertFalse(there(ChatCardsLogic.GONE))
        ui = of(ok(0)); rule.waitForIdle(); assertTrue(there("Updated just now")); assertTrue(top("Disk use") < top("Done. The card")); shoot("loose")
        ui = ChatCardsUi(); rule.waitForIdle(); assertTrue(there(ChatCardsLogic.GONE))
    }

    @Test fun `the line opens what can be done`() {
        val did = ArrayList<String>(); fun at(c: ChatCard) = of(c).copy(onRefresh = { did += "refresh" }, onSwitch = { _, on -> did += "on $on" }, onKeep = { _, page, _ -> did += if (page) "page" else "home" }, onLiveCards = { did += "list" })
        items = listOf(user(1, "Show me my disk"), says(1, answer("one"))); ui = at(ok(0)); chat()
        for (w in listOf(LiveLogic.REFRESH, ChatCardsLogic.KEEP_HOME, ChatCardsLogic.KEEP_PAGE, ChatCardsLogic.SWITCH_OFF, LiveLogic.TITLE)) { rule.onNodeWithTag("live-line").performClick(); rule.waitForIdle(); rule.onNodeWithText(w).performClick(); rule.waitForIdle(); assertFalse(there(LiveLogic.REFRESH)) }
        ui = at(state("retired")); rule.waitForIdle(); rule.onNodeWithTag("live-line").performClick(); rule.waitForIdle()
        assertFalse(there(LiveLogic.REFRESH)); assertFalse(there(ChatCardsLogic.KEEP_PAGE)); assertTrue(there("Newer live cards took its place. Switch it on to go on.")); rule.onNodeWithText(ChatCardsLogic.SWITCH_ON).performClick()
        assertEquals(listOf("refresh", "home", "page", "on false", "list", "on true"), did)
    }
    @Test fun `the sheet`() {
        var c by mutableStateOf(ok(0)); show { ChatCardMenu(c, of(c), onDismiss = {}) }; shoot("sheet")
        c = state("retired"); shoot("sheet-off"); c = state("archived"); rule.waitForIdle(); assertFalse(there(ChatCardsLogic.KEEP_HOME)); assertTrue(there("This project is archived."))
    }

    @Test fun `an older version and a chat without cards keep the written words, and what is read aloud is what is shown`() {
        items = listOf(user(1, "Show me my disk"), says(1, answer("one"))); ui = of(ok(0)); chat()
        rule.onNode(androidx.compose.ui.test.hasContentDescription("Read aloud")).performClick(); assertTrue(spoken.single().contains("47")); assertFalse(spoken.single().contains(DISK)); assertFalse(spoken.single().contains("As of Dec 25, 2026, 2:05 PM"))
    }

    // ---- nothing moves

    private fun long(card: String, after: Int) = (1..12).flatMap { listOf(user(it, "question $it"), says(it, "answer $it")) } + user(20, "Show me my disk") + says(20, answer(card)) + (1..after).flatMap { listOf(user(20 + it, "later question $it"), says(20 + it, "later answer $it")) }
    /** Where each of [marks] stands in every frame while [change] is drawn. */
    private fun frames(marks: List<String>, change: () -> Unit): List<List<Float?>> {
        rule.waitForIdle(); rule.mainClock.autoAdvance = false
        fun now() = marks.map { m -> rule.onAllNodes(hasText(m, substring = true), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.positionInRoot?.y }
        val out = arrayListOf(now()); change()
        repeat(40) { rule.mainClock.advanceTimeByFrame(); out += now() }
        rule.mainClock.autoAdvance = true; rule.waitForIdle(); out += now()
        return out
    }
    private fun still(what: String, f: List<List<Float?>>) { assertTrue("$what: ${f.first()}", f.first().all { it != null }); f.forEachIndexed { n, now -> assertEquals("$what, frame $n", f.first(), now) } }

    @Test fun `at the end of the chat nothing moves when the values come, change, and fail`() {
        items = long("one", 0); ui = ChatCardsUi(loaded = false); chat(); val marks = listOf("Here is your disk", "Tell me when")
        still("the card came", frames(marks) { ui = of(ok(0)) }); still("a shorter one", frames(marks) { ui = of(state("short")) }); still("it failed", frames(marks) { ui = of(state("failed")) })
        still("it was deleted", frames(marks) { ui = ChatCardsUi() }); still("and is back", frames(marks) { ui = of(ok(0)) })
    }

    @Test fun `a card that needs more room at the end pushes up, and the end stays the end`() {
        items = long("one", 0); ui = ChatCardsUi(loaded = false); chat()
        val f = frames(listOf("Tell me when")) { ui = of(state("tall", 1000)) }; still("the end", f)
        assertTrue(there("Nothing else is large")); assertFalse(there("Jump to latest"))
        // Kept from now on: a smaller one leaves the room.
        still("smaller again", frames(listOf("Here is your disk", "Tell me when")) { ui = of(state("short")) })
    }

    @Test fun `in a short chat a card grows into the empty room under it`() {
        items = listOf(user(1, "Show me my disk"), says(1, answer("one"))); ui = of(ok(0)); chat()
        still("what stands over it", frames(listOf("Show me my disk", "Here is your disk")) { ui = of(state("tall", 1000)) })
    }

    @Test fun `reading back nothing scrolls - what is above a growing card stays`() {
        items = long("one", 6); ui = ChatCardsUi(loaded = false); chat(); rule.waitForIdle()
        var n = 0; while (!(there("Here is your disk") && top("Here is your disk") > 150f) && n++ < 30) { rule.onRoot().performTouchInput { swipeDown(startY = 500f, endY = 800f, durationMillis = 400) }; rule.waitForIdle() }
        assertTrue(there("Jump to latest"))
        still("the card came", frames(listOf("Here is your disk", "Tell me when")) { ui = of(ok(0)) })
        still("a taller one", frames(listOf("Here is your disk")) { ui = of(state("tall", 1000)) }); assertTrue(there("Jump to latest"))
    }

    @Test fun `a card over the edge grows without moving what is read under it`() {
        items = long("one", 10); ui = ChatCardsUi(loaded = false); chat(); rule.waitForIdle()
        var n = 0; while (!there("Tell me when") && n++ < 30) { rule.onRoot().performTouchInput { swipeDown(startY = 500f, endY = 700f, durationMillis = 400) }; rule.waitForIdle() }
        assertTrue("its start is over the edge", !there("Here is your disk") || top("Here is your disk") < 250f)
        still("what stands under it", frames(listOf("later question 1")) { ui = of(state("tall", 1000)) })
    }

    // The first reading has figures only, the graph comes with a later one.
    private fun reading(k: String) = of(*chatCards.obj("readings")!!.obj(k)!!.arr("cards")!!.map { card(it as JsonObject, 1000) }.toTypedArray())
    private fun readings() = chatCards.obj("readings")!!.str("answer")!!
    private fun graphs(n: Int) = assertEquals(n, chatCards.obj("readings")!!.obj("third")!!.arr("cards")!!.count { "\"chart\"" in it.toString() })

    @Test fun `a graph that comes later, at the end of the chat, moves nothing under it`() {
        graphs(2); items = long("one", 0).dropLast(1) + says(20, readings()); ui = reading("first"); chat()
        assertTrue(there("6.1 of 11.6 GiB"))
        still("the graphs came", frames(listOf("Both go on by themselves")) { ui = reading("third") })
        assertTrue(there("6.2 of 11.6 GiB")); assertFalse(there("Jump to latest"))
    }

    @Test fun `a graph that comes later moves nothing over it while reading back`() {
        items = long("one", 6).map { if (it.key == says(20, "").key) says(20, readings()) else it }; ui = reading("first"); chat(); rule.waitForIdle()
        var n = 0; while (!(there("Both of them") && top("Both of them") > 150f) && n++ < 30) { rule.onRoot().performTouchInput { swipeDown(startY = 500f, endY = 800f, durationMillis = 400) }; rule.waitForIdle() }
        assertTrue(there("Jump to latest"))
        still("the graphs came", frames(listOf("Both of them", "Load 15")) { ui = reading("third") }); assertTrue(there("Jump to latest"))
    }

    @Test fun `figures first, then the graph`() {
        items = listOf(user(1, "Show me load and disk"), says(1, readings())); ui = reading("first"); chat(); shoot("reading-1")
        ui = reading("third"); shoot("reading-3")
    }

    @Test @Config(qualifiers = "w411dp-h900dp-xxhdpi") fun `on a larger phone`() { items = listOf(user(1, "Disk and fern?"), says(1, answer("two"))); ui = of(ok(0), ok(1, 300_000)); chat(); shoot("two-411") }
}
