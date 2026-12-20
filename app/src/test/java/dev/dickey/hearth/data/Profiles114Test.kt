package dev.dickey.hearth.data

import dev.dickey.hearth.model.Profile
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.LibraryApi
import dev.dickey.hearth.ui.theme.AccentChoice
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 1.14: the active profile scopes what the app asks for, and each profile has its own colour. */
class Profiles114Test {
    private fun ok(body: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()
    private fun cfg(s: MockWebServer) = dev.dickey.hearth.model.ServerConfig(s.url("/").toString().trimEnd('/'), "tok")

    @Test fun `switching the profile changes the query of every list`() = runTest {
        val server = MockWebServer()
        repeat(6) { server.enqueue(ok("""{"chats":[],"nextBefore":null,"unreadCount":0,"items":[],"approvals":[],"nextCursor":null}""")) }
        server.start()
        var active: String? = "personal"
        val chats = ChatsApi(OkHttpClient(), { active }) { cfg(server) }
        val brain = BrainApi(OkHttpClient(), { active }) { cfg(server) }
        val lib = LibraryApi(OkHttpClient(), { active }) { cfg(server) }
        chats.list(); active = "work"; chats.list(); chats.search("x")
        runCatching { brain.list("memory") }; runCatching { lib.artifacts() }
        val paths = (0 until 5).map { server.takeRequest().url }
        assertEquals("personal", paths[0].queryParameter("profile"))
        assertEquals("work", paths[1].queryParameter("profile"))
        assertEquals("work", paths[2].queryParameter("profile"))
        assertEquals("work", paths[3].queryParameter("profile"))
        assertEquals("work", paths[4].queryParameter("profile"))
        server.close()
    }

    @Test fun `an unknown profile sends nothing extra`() = runTest {
        val server = MockWebServer(); server.enqueue(ok("""{"chats":[],"nextBefore":null,"unreadCount":0}""")); server.start()
        ChatsApi(OkHttpClient()) { cfg(server) }.list()
        assertNull(server.takeRequest().url.queryParameter("profile")); server.close()
    }

    @Test fun `accent defaults follow the profile`() {
        val gold = AccentChoice.Gold
        fun p(id: String, template: String = "custom") = Profile(id, id, template = template)
        assertEquals(gold, ProfileAccents.defaultFor(p("personal", "personal"), gold))
        assertEquals(AccentChoice.Blue, ProfileAccents.defaultFor(p("work", "work"), gold))
        assertEquals(AccentChoice.Green, ProfileAccents.defaultFor(p("homelab", "homelab"), gold))
        assertEquals(ProfileAccents.forId("garden"), ProfileAccents.defaultFor(p("garden"), gold))   // stable
        assertNotEquals(gold, ProfileAccents.forId("garden"))
    }

    @Test fun `a notification for another profile switches first, one for this profile or an unknown one does not`() {
        assertEquals("work", ProfileRouting.switchTarget("work", "personal"))
        assertNull(ProfileRouting.switchTarget("work", "work"))
        assertNull(ProfileRouting.switchTarget(null, "work"))
        assertNull(ProfileRouting.switchTarget("work", null))
    }

    @Test fun `recent models and the last chat are kept per profile`() = runTest {
        val tmp = org.junit.rules.TemporaryFolder().also { it.create() }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob())
        val s = SettingsStore(androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("a.preferences_pb").also { it.delete() } }, dev.dickey.hearth.data.PlainSecretBox())
        s.addRecentModel("x", "m1", "personal"); s.addRecentModel("y", "m2", "work")
        assertEquals(listOf("x|m1"), s.recentModelsFor("personal").first()); assertEquals(listOf("y|m2"), s.recentModelsFor("work").first())
        assertEquals(listOf("x|m1"), s.recentModels.first())     // Personal keeps the original key
        s.setLastChat("personal", "c1"); s.setLastChat("work", "c9")
        assertEquals("c1", s.lastChat("personal")); assertEquals("c9", s.lastChat("work")); assertNull(s.lastChat("homelab"))
        scope.cancel()
    }
}
