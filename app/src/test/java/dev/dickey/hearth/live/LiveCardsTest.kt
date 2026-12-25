package dev.dickey.hearth.live

import dev.dickey.hearth.data.LivesRepository
import dev.dickey.hearth.feature.chat.ApprovalText
import dev.dickey.hearth.feature.chat.UiNode
import dev.dickey.hearth.feature.home.HomeSection
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.feature.live.Live
import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.feature.live.LiveState
import dev.dickey.hearth.feature.live.LiveWidget
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** docs/fixtures/live-widgets.json: made up, and the desktop app is tested against the same file. */
internal val liveFixture: JsonObject by lazy { parseObject((File("../docs/fixtures/live-widgets.json").takeIf { it.exists() } ?: File("docs/fixtures/live-widgets.json")).readText())!! }
internal fun liveHome(vararg cards: String): JsonObject = parseObject("""{"v":1,"home":[${cards.joinToString(",") { liveFixture.obj("cards")!!.obj(it).toString() }}]}""")!!

/** Cards that keep themselves up to date: what is drawn of one, its words, the list, and when the server is told that somebody looks. */
class LiveCardsTest {
    private fun JsonObject.each(k: String) = arr(k)!!.map { it as JsonObject }
    private fun card(name: String) = LayoutLogic.read(liveHome(name))!!.sections.single() as HomeSection.Card

    private fun tree(n: UiNode): String = n.type + n.p + n.kids.map(::tree)

    @Test fun `a live card is its block, and what the app does not know is drawn as it came`() {
        fun whole(name: String) = LayoutLogic.read(JsonObject(liveHome(name).let { d -> d + ("home" to JsonArray(d.each("home").map { JsonObject(it - "live") })) }))!!.sections.single() as HomeSection.Card
        for (name in listOf("ok", "stale", "off", "graph")) { assertTrue(name, card(name).live != null); assertEquals(name, tree(whole(name).ui.root.kids.first()), tree(card(name).ui.root)) }
        for (name in listOf("removed", "misfit", "bareId", "unknownState")) { assertNull(name, card(name).live); assertEquals(name, tree(whole(name).ui.root), tree(card(name).ui.root)) }
        assertEquals(LiveState.Stale, card("stale").live!!.state)
        // A block that this app cannot draw: the server's words are better than nothing.
        val odd = """{"v":1,"home":[{"type":"card","id":"a","live":{"id":"w","state":"ok","at":1},"ui":{"type":"stack","children":[{"type":"globe"},{"type":"text","text":"Updated 2:05 PM"}]}}]}"""
        assertNull((LayoutLogic.read(parseObject(odd))!!.sections.single() as HomeSection.Card).live)
    }

    @Test fun `the line and the paces are the ones both apps say`() {
        val now = liveFixture.long("now")!!
        for (l in liveFixture.each("lines")) {
            val live = LiveLogic.live(JsonObject(l + ("id" to kotlinx.serialization.json.JsonPrimitive("w"))))!!
            val got = LiveLogic.line(live, now, l.bool("connected") == true)
            assertEquals(l.str("words") to l.bool("warns"), got.words to got.warns)
        }
        for (e in liveFixture.arr("every")!!) (e as JsonArray).let { assertEquals(it[1].let { w -> (w as kotlinx.serialization.json.JsonPrimitive).content }, LiveLogic.every((it[0] as kotlinx.serialization.json.JsonPrimitive).content.toLong())) }
    }

    @Test fun `the list, and nothing of a later server stops it`() {
        val all = LiveLogic.list(liveFixture)
        assertEquals(liveFixture.each("rows").map { Triple(it.str("title"), it.str("about"), it.bool("script")) }, all.map { Triple(it.name, it.about, it.script != null) })
        assertEquals(listOf(true, true, true, false, false), all.map { it.placed })
        val odd = LiveLogic.list(parseObject("""{"widgets":[{"id":"a","state":"paused","on":false},{"id":""},7,{"id":"b","state":"new","source":null}]}""")!!)
        assertEquals(listOf(LiveState.Off, LiveState.Stale), odd.map { it.live.state })
        assertEquals(emptyList<LiveWidget>(), LiveLogic.list(JsonObject(emptyMap())))
    }

    @Test fun `the server says that it has them`() {
        assertTrue(ServerFeatures.of(liveFixture.obj("features")).widgets)
        assertFalse(ServerFeatures.of(parseObject("""{"layout":2}""")).widgets)
    }

    @Test fun `its approval cannot be allowed from a notification`() {
        assertFalse(ApprovalText.noteMayAllow("df --output=pcent /", false, "hearth_layout"))
    }

    // ---- the calls

    private class Server : ProjectsApi(OkHttpClient(), { null }) {
        val calls = ArrayList<String>()
        var no: ProjectsException? = null
        var on = true
        /** Happens once while the list is on its way. */
        var meanwhile: (suspend () -> Unit)? = null
        private fun call(name: String) { calls += name; no?.let { throw it } }
        override suspend fun widgets(profile: String): List<LiveWidget> { call("list"); meanwhile?.let { meanwhile = null; it() }; return listOf(LiveWidget(Live("w", if (on) LiveState.Ok else LiveState.Off, 1L, null), "Disk", true, on, "A script", 300, "df")) }
        override suspend fun look(profile: String) = call("look $profile")
        override suspend fun refreshWidget(profile: String, id: String) = call("refresh $id")
        override suspend fun switchWidget(profile: String, id: String, on: Boolean) { call("switch $id $on"); this.on = on }
        override suspend fun deleteWidget(profile: String, id: String) = call("delete $id")
    }
    private val server = Server()
    private var time = 5_000L
    private var shown = 0
    private val lives = LivesRepository(server, { shown++ }) { time }

    @Test fun `somebody looks - said once a minute, and what is shown is read again only after nobody did`() = runBlocking {
        assertEquals(60_000L, lives.look("personal")); assertEquals(1, shown)
        time += 20_000; assertEquals("too soon to say it again", 40_000L, lives.look("personal")); assertEquals(1, server.calls.size)
        time += 40_000; assertEquals(60_000L, lives.look("personal")); assertEquals(1, shown)
        time += 130_000; lives.look("personal"); assertEquals("the server sent no event meanwhile", 2, shown)
        lives.look("work"); assertEquals(3, shown); assertEquals("look work", server.calls.last())
        // Not heard: the next time counts as the first.
        time += 60_000; server.no = ProjectsException("no"); lives.look("work"); time += 1; server.no = null; lives.look("work"); assertEquals(4, shown)
    }

    @Test fun `a switch and a refresh are read again, and a no is said`() = runBlocking {
        lives.load("personal"); assertTrue(lives.state.value.lists["personal"]!!.single().on)
        assertNull(lives.switch("personal", "w", false)); assertFalse(lives.state.value.lists["personal"]!!.single().on); assertEquals(1, shown)
        server.no = ProjectsException("too soon", 429, "slow_down"); assertEquals("It was read a moment ago", lives.refresh("personal", "w"))
        server.no = ProjectsException("no"); assertEquals("Couldn\u2019t reach the server", lives.delete("personal", "w"))
        assertEquals("the list stays", 1, lives.state.value.lists["personal"]!!.size)
        assertEquals(emptySet<String>() to emptySet<String>(), lives.state.value.reading to lives.state.value.changing)
    }

    @Test fun `a list on its way while a card is read is asked for again, and never waits for ever`() = runBlocking {
        server.meanwhile = { assertNull(lives.refresh("personal", "w")) }
        lives.load("personal"); assertEquals(listOf("list", "refresh w", "list"), server.calls.toList()); assertEquals(1, lives.state.value.lists["personal"]!!.size)
    }
}
