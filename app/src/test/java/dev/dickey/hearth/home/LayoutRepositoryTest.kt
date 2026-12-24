package dev.dickey.hearth.home

import dev.dickey.hearth.data.LayoutRepository
import dev.dickey.hearth.data.LayoutState
import dev.dickey.hearth.data.LayoutStore
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.home.HomeSection
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

/** The layout of Home on this phone: what comes from the server, what stays without it, and the ways back. Invented data. */
class LayoutRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun end() { scope.cancel() }

    /** The server: one layout document per rev for each profile. */
    private class Server : ProjectsApi(OkHttpClient(), { null }) {
        val docs = HashMap<String, HashMap<Long, JsonObject>>()
        val now = HashMap<String, Long>()
        val calls = CopyOnWriteArrayList<String>()
        @Volatile var down = false
        @Volatile var refuse: ProjectsException? = null
        /** Set: the next answer is made now and handed over when this completes. */
        @Volatile var hold: CompletableDeferred<Unit>? = null
        fun give(profile: String, rev: Long, doc: JsonObject) { docs.getOrPut(profile) { HashMap() }[rev] = doc; now[profile] = rev }
        private fun answer(p: String, previous: Long? = null) = buildJsonObject { val rev = now[p] ?: 0L; put("layout", docs[p]?.get(rev) ?: JsonNull); put("rev", rev); previous?.let { put("previous", it) } }
        private suspend fun call(name: String, act: () -> JsonObject): JsonObject {
            calls += name
            if (down) throw ProjectsException("no", 0)
            refuse?.let { throw it }
            val a = act(); hold?.let { hold = null; it.await() }
            return a
        }
        override suspend fun layout(profile: String) = call("get $profile") { answer(profile) }
        override suspend fun restoreLayout(profile: String, rev: Long) = call("restore $profile $rev") {
            val was = now[profile] ?: 0L
            if (rev != 0L && docs[profile]?.containsKey(rev) != true) throw ProjectsException("gone", 409, "conflict")
            now[profile] = rev; answer(profile, was)
        }
        override suspend fun resetLayout(profile: String) = call("reset $profile") { val was = now[profile] ?: 0L; now[profile] = 0L; answer(profile, was) }
    }
    private val api = Server()
    private val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 16)
    private val connected = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    @Volatile private var profile: String? = "personal"
    @Volatile private var has = true
    private fun store() = LayoutStore(tmp.root)
    private fun repo(store: LayoutStore = store()) = LayoutRepository(api, { if (api.down) throw ProjectsException("no", 0) else has }, { profile }, { "https://hearth.example.com" }, store, frames, connected, scope)

    private fun doc(limit: Int, extra: String = "") = parseObject("""{"v":1$extra,"home":[{"type":"chats","limit":$limit}]}""")!!
    private val broken = parseObject("""{"v":9,"home":[{"type":"chats","limit":1}]}""")!!
    private fun LayoutState.limit() = (shown?.sections?.single() as? HomeSection.Chats)?.limit
    private fun push(p: String, rev: Long, doc: JsonObject?) = runBlocking { frames.emit(Frame("layout.changed", null, null, buildJsonObject { put("type", "layout.changed"); put("profile", p); put("rev", rev); put("layout", doc ?: JsonNull) })) }
    private fun wait(what: String, cond: () -> Boolean) = runBlocking { eventually(what = what, cond = cond) }

    @Test fun `without the feature nothing is asked and nothing shows`() = runBlocking {
        has = false; api.give("personal", 7, doc(3))
        val r = repo(); assertTrue(r.refresh())
        push("personal", 8, doc(4)); r.refresh()
        assertEquals(emptyList<String>(), api.calls.toList())
        assertEquals(LayoutState(profile = "personal"), r.state.value)
        assertNull(r.reset())
        assertEquals(ThemeChoice.Dark, r.state.value.theme(ThemeChoice.Dark))
    }

    @Test fun `a layout switched off on the server is gone here, and back when it is on again`() = runBlocking {
        api.give("personal", 7, doc(3)); val r = repo(); r.refresh(); assertEquals(3, r.state.value.limit())
        api.refuse = ProjectsException("off", 404, "not_found", parseObject("""{"error":"not_found","what":"feature"}""")); r.refresh()
        assertFalse(r.state.value.available); assertNull(r.state.value.shown); assertFalse(r.state.value.notice)
        assertNull("nor after a restart", repo().also { it.restore() }.state.value.shown)
        api.refuse = null; connected.emit(2); wait("the layout again") { r.state.value.limit() == 3 }
    }

    @Test fun `it changes live, and only for the profile on screen`() = runBlocking {
        api.give("personal", 7, doc(3)); val r = repo(); r.refresh()
        // Looked at before the next event, which would cover it.
        push("work", 9, doc(9)); delay(200); assertEquals(3, r.state.value.limit()); assertEquals(7L, r.state.value.rev)
        push("personal", 8, doc(4)); wait("the new one") { r.state.value.limit() == 4 }
        assertEquals(8L, r.state.value.rev)
        push("personal", 8, doc(5)); wait("new content under the same rev") { r.state.value.limit() == 5 }
        push("personal", 0, null); wait("the standard one") { r.state.value.shown == null }
        assertFalse(r.state.value.custom)
    }

    @Test fun `an answer older than a change does not take it back`() = runBlocking {
        api.give("personal", 7, doc(3)); val r = repo(); r.refresh()
        val gate = CompletableDeferred<Unit>(); api.hold = gate
        val slow = launch(Dispatchers.Default) { r.refresh() }
        wait("the call") { api.calls.size == 2 }
        api.give("personal", 8, doc(4)); push("personal", 8, doc(4)); wait("the change") { r.state.value.limit() == 4 }
        gate.complete(Unit); slow.join()
        assertEquals(4, r.state.value.limit()); assertEquals(8L, r.state.value.rev)
    }

    @Test fun `it is there without a connection, for its own profile and server`() = runBlocking {
        api.give("personal", 7, doc(3, ""","accent":"teal"""")); api.give("work", 2, doc(8)); repo().refresh()
        api.down = true
        val r = repo(); r.restore()
        assertEquals(3, r.state.value.limit()); assertEquals(AccentChoice.Teal, r.state.value.accent(AccentChoice.Gold))
        profile = "work"; r.turn(); assertNull("nothing of the other profile", r.state.value.shown); r.refresh(); assertNull(r.state.value.shown)
        assertNull(r.state.value.copy(profile = "personal", available = true).of("work").shown)
        profile = "personal"; r.turn(); assertEquals(3, r.state.value.limit())
    }

    @Test fun `one that cannot be drawn leaves the last good one, and says so`() = runBlocking {
        api.give("personal", 7, broken); val r = repo(); r.refresh()
        assertNull(r.state.value.shown); assertTrue(r.state.value.notice); assertTrue(r.state.value.custom)
        api.give("personal", 8, doc(3)); r.refresh(); assertFalse(r.state.value.notice)
        push("personal", 9, broken); wait("the line") { r.state.value.notice }
        assertEquals(3, r.state.value.limit()); assertEquals(9L, r.state.value.rev)
        assertTrue("after a restart too", repo().also { it.restore() }.state.value.let { it.notice && it.limit() == 3 })
    }

    @Test fun `a file that was damaged is the standard home`() = runBlocking {
        api.give("personal", 7, doc(3)); repo().refresh(); api.down = true
        tmp.root.listFiles()!!.filter { it.name.endsWith(".json") }.also { assertEquals(1, it.size) }.forEach { it.writeText("{\"on\":true,\"rev\":") }
        val r = repo(); r.restore(); assertNull(r.state.value.shown)
        api.down = false; r.refresh(); assertEquals(3, r.state.value.limit())
    }

    // ---- the ways back

    @Test fun `back to the standard one shows at once and is told to the server`() = runBlocking {
        api.give("personal", 7, doc(3)); val r = repo(); r.refresh()
        assertEquals(7L, r.reset()); assertNull(r.state.value.shown); assertFalse(r.state.value.custom)
        wait("the server knows") { api.now["personal"] == 0L && !r.state.value.resetting }
        assertEquals(listOf("get personal", "get personal", "reset personal"), api.calls.toList())
        r.back(7) {}.join(); assertEquals(3, r.state.value.limit()); assertEquals(7L, api.now["personal"])
    }

    @Test fun `without a connection it is kept and told later, after a restart too`() = runBlocking {
        api.give("personal", 7, doc(3)); repo().refresh(); api.down = true
        val r = repo(); r.restore(); assertEquals(7L, r.reset()); assertNull(r.state.value.shown)
        wait("the try") { api.calls.isNotEmpty() }
        val again = repo(); again.restore(); assertNull("the app was closed meanwhile", again.state.value.shown); assertFalse(again.state.value.custom)
        api.down = false; connected.emit(1); wait("the server knows") { api.now["personal"] == 0L }
        assertNull(again.state.value.shown)
    }

    @Test fun `undo without a connection brings it back, and nothing is sent later`() = runBlocking {
        api.give("personal", 7, doc(3)); val r = repo(); r.refresh(); api.down = true; r.reset()
        val said = CopyOnWriteArrayList<String>()
        r.back(7) { said += it }.join()
        assertEquals(3, r.state.value.limit()); assertEquals(emptyList<String>(), said.toList())
        api.down = false; r.refresh(); assertEquals(7L, api.now["personal"]); assertEquals(3, r.state.value.limit())
        assertFalse(api.calls.any { it.startsWith("reset") })
    }

    @Test fun `a layout made after an unsent reset stays`() = runBlocking {
        api.give("personal", 7, doc(3)); val r = repo(); r.refresh(); api.down = true; r.reset(); r.refresh()
        api.give("personal", 8, doc(6)); api.down = false; r.refresh()
        assertEquals(6, r.state.value.limit()); assertEquals(8L, api.now["personal"])
    }

    @Test fun `new figures on a card do not end a reset`() = runBlocking {
        api.give("personal", 7, doc(3)); val r = repo(); r.refresh(); api.refuse = ProjectsException("busy", 503); r.reset()
        push("personal", 7, doc(4)); r.refresh(); assertNull(r.state.value.shown)
        api.refuse = null; r.refresh(); assertEquals(0L, api.now["personal"])
    }

    @Test fun `what cannot be brought back is said`() = runBlocking {
        api.give("personal", 7, doc(3)); val r = repo(); r.refresh()
        val said = CopyOnWriteArrayList<String>()
        r.back(4) { said += it }.join(); api.down = true; r.back(6) { said += it }.join()
        assertEquals(listOf(LayoutRepository.GONE, LayoutRepository.OFFLINE), said.toList()); assertEquals(3, r.state.value.limit())
    }

    // ---- colors

    @Test fun `the person's own theme and accent win until there is another layout`() = runBlocking {
        val colors = ""","theme":"light","accent":"teal""""
        api.give("personal", 7, doc(3, colors)); val r = repo(); r.refresh()
        fun look() = r.state.value.theme(ThemeChoice.Dark) to r.state.value.accent(AccentChoice.Gold)
        assertEquals(ThemeChoice.Light to AccentChoice.Teal, look())
        r.chose(theme = true); assertEquals(ThemeChoice.Dark to AccentChoice.Teal, look())
        r.chose(accent = true); assertEquals(ThemeChoice.Dark to AccentChoice.Gold, look())
        push("personal", 7, doc(4, colors)); wait("the figures") { r.state.value.limit() == 4 }
        assertEquals("new figures take nothing back", ThemeChoice.Dark to AccentChoice.Gold, look())
        assertEquals("nor does a restart", ThemeChoice.Dark, repo().also { it.restore() }.state.value.theme(ThemeChoice.Dark))
        // The server has it too: the reset below asks it at once, and an older answer would bring that older layout back.
        api.give("personal", 8, doc(4, colors)); push("personal", 8, doc(4, colors)); wait("the next") { r.state.value.rev == 8L }
        assertEquals(ThemeChoice.Light to AccentChoice.Teal, look())
        r.reset(); assertEquals("the standard one brings no colors", ThemeChoice.Dark to AccentChoice.Gold, look())
    }

    // ---- a layout that stops the app

    @Test fun `one that stopped the app is not drawn again`() = runBlocking {
        api.give("personal", 7, doc(3)); val r = repo(); r.refresh()
        r.drawing(r.state.value)   // and the app is gone
        val next = repo(); next.restore()
        assertNull(next.state.value.shown); assertTrue(next.state.value.blocked); assertTrue(next.state.value.notice); assertTrue(next.state.value.custom)
        next.refresh(); assertNull("the server still has it", next.state.value.shown)
        assertNull("once is enough", repo().also { it.restore() }.state.value.shown)
        api.give("personal", 8, doc(4)); next.refresh(); assertEquals(4, next.state.value.limit()); assertFalse(next.state.value.notice)
    }

    @Test fun `one that was drawn is not suspected`() = runBlocking {
        api.give("personal", 7, doc(3)); val r = repo(); r.refresh()
        r.drawing(r.state.value); r.drawn(r.state.value); r.drawing(r.state.value)
        assertNotNull(repo().also { it.restore() }.state.value.shown)
    }
}
