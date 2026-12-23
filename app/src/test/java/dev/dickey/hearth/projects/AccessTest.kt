package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.AccessStore
import dev.dickey.hearth.feature.profiles.AccessLogic
import dev.dickey.hearth.feature.projects.Tone
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ProjectsApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** Projects, part 7 without a screen: what "Models and logins" says, and switches that never show a state the server did not confirm. */
class AccessTest {
    private val fake = FakeProjects()
    private val server = fake.server()
    private val cfg = ServerConfig(server.url("/").toString().trimEnd('/'), "test-token")
    private val api = ProjectsApi(OkHttpClient()) { cfg }
    private val utc = ZoneId.of("UTC")
    private val now = 1_798_003_600_000L // 5:26 AM UTC
    private val day = 86_400_000L
    @After fun tearDown() { runCatching { server.close() } }

    private fun row(p: JsonObject, profile: String = "Work") = AccessLogic.row(ProjectParse.access(fake.accessOf("work", listOf(p))).providers.single(), profile, now, utc)
    private fun claude(enabled: Boolean = true, status: String = "ready", account: JsonObject? = fake.account(), message: String? = null) = fake.provider("claude-code", "Claude", "claude", enabled, status, message, 4, account = account)

    @Test fun `a ready provider says how many models, and where its key ends`() {
        assertEquals("3 models · on your server", row(fake.provider("llm-collective", "LLM Collective", "builtin")).line)
        assertEquals("41 models · key ends a1b2", row(fake.provider("mine", "Example AI", models = 41, keyHint = "sk-…a1b2")).line)
        assertEquals("1 model", row(fake.provider("one", "One", models = 1)).line)
        val r = row(fake.provider("llm-collective", "LLM Collective", "builtin"))
        assertEquals("LLM Collective. 3 models, on your server. Opens details.", r.spoken); assertEquals("Use LLM Collective in Work", r.switchLabel)
    }

    @Test fun `off says off first, and still says what is wrong`() {
        assertEquals("Off in Work", row(fake.provider("x", "Example AI", enabled = false)).line)
        assertEquals("Off in Work · No key saved", row(fake.provider("x", "Example AI", enabled = false, status = "no_key")).line)
        val gone = row(fake.provider("x", "Example AI", enabled = false, status = "unavailable", message = "Not installed on the server"))
        assertEquals("Off in Work · Not installed on the server", gone.line); assertFalse(gone.canSwitch)
        // On but not installed: it can still be switched off.
        assertTrue(row(fake.provider("x", "Example AI", status = "unavailable")).canSwitch)
        assertEquals(Tone.Act, row(fake.provider("x", "Example AI", status = "unreachable")).tone)
        assertEquals("Not answering right now", row(fake.provider("x", "Example AI", status = "unreachable")).line)
    }

    @Test fun `Claude says it is one shared account, and warns before the sign-in or a limit runs out`() {
        assertEquals("Signed in · one account for every profile", row(claude()).line)
        assertEquals("Not signed in", row(claude(status = "not_signed_in", account = fake.account(signedIn = false))).line)
        assertEquals(Tone.Bad, row(claude(status = "not_signed_in", account = fake.account(signedIn = false))).tone)
        assertEquals("Sign-in ends in 3 days", row(claude(account = fake.account(expiresAt = now + 3 * day))).line)
        assertEquals("Sign-in ends tomorrow", row(claude(account = fake.account(expiresAt = now + day))).line)
        assertEquals("Sign-in ends today", row(claude(account = fake.account(expiresAt = now + 3_600_000))).line)
        assertEquals("Signed in · one account for every profile", row(claude(account = fake.account(expiresAt = now + 30 * day))).line)
        val weekly = buildJsonObject { put("fiveHour", fake.window(62, now + 3_600_000)); put("weekly", fake.window(100, now + 2 * day + 3 * 3_600_000 + 34 * 60_000, true)); put("exhausted", "weekly"); put("at", now) }
        assertEquals("This week\u2019s limit is used up · back Fri 9:00 AM", row(claude(account = fake.account(limits = weekly))).line)
        val five = buildJsonObject { put("fiveHour", fake.window(100, now + 3_600_000, true)); put("exhausted", "fiveHour") }
        assertEquals("The 5-hour limit is used up · back 6:26 AM", row(claude(account = fake.account(limits = five))).line)
        assertEquals("Not installed on the server", row(claude(status = "unavailable", account = null)).line)
    }

    @Test fun `limits are read out with a 12-hour time, and an unknown figure is never shown as zero`() {
        val a = ProjectParse.access(fake.accessOf("work", listOf(claude(account = fake.account(limits = buildJsonObject { put("fiveHour", fake.window(null, null)); put("weekly", fake.window(62, now + 2 * day)) }))))).providers.single().account!!
        val w = AccessLogic.limit("This week", a.windows!!.weekly, utc)!!
        assertEquals("62% used", w.used); assertEquals("Starts again Friday at 5:26 AM", w.resets); assertEquals("This week, 62 percent used, starts again Friday at 5:26 AM", w.spoken)
        val f = AccessLogic.limit("These 5 hours", a.windows!!.fiveHour, utc)!!
        assertEquals("Not known yet", f.used); assertNull(f.fraction); assertNull(f.resets)
        assertNull(AccessLogic.limit("This week", null, utc))
        // No limits reported at all: no section.
        assertNull(ProjectParse.access(fake.accessOf("work", listOf(claude()))).providers.single().account!!.windows)
        assertTrue(AccessLogic.endsOn(now + 25 * day, now, utc).endsWith(" · in 25 days"))
    }

    @Test fun `logins say who, not set up, or not working`() {
        val a = ProjectParse.access(fake.accessOf("work", emptyList(), listOf(fake.login("github", "GitHub", "signed_in", "sam"), fake.login("forgejo", "Forgejo", "not_set", message = "Not set up. It is added on the server."), fake.login("x", "Other", "error"))))
        assertEquals(listOf("sam", "Not set up", "Not working"), a.logins.map { AccessLogic.loginLine(it).first })
        assertEquals("Not set up. It is added on the server.", AccessLogic.loginDetail(a.logins[1]))
        assertEquals("Other didn\u2019t accept the saved login. It is fixed on the server.", AccessLogic.loginDetail(a.logins[2]))
        assertFalse(a.defaultModelBlocked)
        assertTrue(ProjectParse.access(fake.accessOf("work", emptyList(), blocked = true)).defaultModelBlocked)
    }

    @Test fun `the sentences after a switch and for a chat whose model is off`() {
        assertEquals("Example AI is off in Work. 4 chats were using it.", AccessLogic.switchedOff("Example AI", "Work", 4))
        assertEquals("Example AI is off in Work. 1 chat was using it.", AccessLogic.switchedOff("Example AI", "Work", 1))
        assertEquals("Example AI is off in Work.", AccessLogic.switchedOff("Example AI", "Work", 0))
        assertEquals("Claude Sonnet is switched off. Pick another.", AccessLogic.blockedDefault("Claude Sonnet"))
        fun m(usable: Boolean?, code: String? = null, reason: String? = null) = ModelInfo("m", "M", "example", 1000, usable = usable, reasonCode = code, reason = reason)
        assertEquals("Example AI is switched off for Work. Pick another model to carry on.", AccessLogic.chatBlocked(m(false, "off_for_profile"), "Example AI", "Work"))
        assertEquals("Example AI has no key saved. Pick another model to carry on.", AccessLogic.chatBlocked(m(false, "no_key"), "Example AI", "Work"))
        assertEquals("Claude isn\u2019t signed in on the server. Pick another model to carry on.", AccessLogic.chatBlocked(m(false, "not_signed_in"), "Claude", "Work"))
        assertEquals("Being updated. Pick another model to carry on.", AccessLogic.chatBlocked(m(false, "unavailable", "Being updated."), "Example AI", "Work")?.replace("..", "."))
        assertNull(AccessLogic.chatBlocked(m(true), "Example AI", "Work")); assertNull(AccessLogic.chatBlocked(m(null), "Example AI", "Work")); assertNull(AccessLogic.chatBlocked(null, "Example AI", "Work"))
        // The server still lets a message through to a provider that is not answering.
        assertNull(AccessLogic.chatBlocked(m(false, "unreachable"), "Example AI", "Work"))
    }

    // ---- the switches, against the server

    private fun seed() { fake.access["work"] = fake.accessOf("work", listOf(claude(), fake.provider("mine", "Example AI", models = 41)), listOf(fake.login("github", "GitHub", "signed_in", "sam"))) }

    @Test fun `switching off tells how many chats were using it, and switching on again undoes it`() = runBlocking {
        seed(); fake.chatsUsing["mine"] = 4
        val store = AccessStore(api)
        store.load("work")
        assertTrue(store.state.value["work"]!!.isOn("mine"))
        assertEquals(4, store.set("work", "mine", false))
        assertFalse(store.state.value["work"]!!.isOn("mine")); assertTrue(store.state.value["work"]!!.moving.isEmpty())
        assertEquals(0, store.set("work", "mine", true))
        assertTrue(store.state.value["work"]!!.isOn("mine"))
    }

    @Test fun `a refused switch goes back to where it was and says why`() = runBlocking {
        seed()
        val store = AccessStore(api); store.load("work")
        fake.failNext("PATCH /api/profiles/work/access", 403, "forbidden", "Only you can change these switches.")
        assertNull(store.set("work", "mine", false))
        val st = store.state.value["work"]!!
        assertTrue(st.isOn("mine")); assertEquals("Only you can change these switches.", st.problem)
        // The next good load clears the sentence.
        store.load("work"); assertNull(store.state.value["work"]!!.problem)
    }

    @Test fun `with no connection the switch is not left looking moved, and the list that was loaded stays`() = runBlocking {
        seed()
        val store = AccessStore(api); store.load("work")
        val dead = AccessStore(ProjectsApi(OkHttpClient()) { ServerConfig("http://localhost:1", "t") })
        dead.load("work")
        assertEquals("Couldn\u2019t load the switches: no connection.", dead.state.value["work"]!!.problem); assertNull(dead.state.value["work"]!!.access)
        assertNull(dead.set("work", "mine", false))
        assertEquals("Couldn\u2019t change the switch: no connection. It is as it was.", dead.state.value["work"]!!.problem)
        fake.failNext("GET /api/profiles/work/access", 500, "internal", "The server had a problem.")
        store.load("work")
        assertEquals(2, store.state.value["work"]!!.access!!.providers.size); assertEquals("The server had a problem.", store.state.value["work"]!!.problem)
    }

    @Test fun `asking the server to check the logins again sends refresh`() = runBlocking {
        seed()
        AccessStore(api).load("work", refresh = true)
        assertTrue(fake.requests.any { it == "GET /api/profiles/work/access?refresh=1" })
    }
}
