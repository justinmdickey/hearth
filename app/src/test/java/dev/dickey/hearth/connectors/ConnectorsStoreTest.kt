package dev.dickey.hearth.connectors

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ConnectorsCache
import dev.dickey.hearth.data.ConnectorsStore
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.profiles.ConnectorLogic
import dev.dickey.hearth.model.ConnectorState
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ProjectsApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What is sent for a connector, and what the phone shows when the server refuses, is slow or is gone. Invented connectors only. */
class ConnectorsStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val fake = FakeProjects()
    private lateinit var web: MockWebServer
    private var down = false
    private lateinit var api: ProjectsApi
    private lateinit var store: ConnectorsStore
    private val path = "/api/profiles/work/connectors"

    @Before fun setUp() {
        fake.features["connectors"] = 1
        fake.connectors["work"] = mutableListOf(
            fake.connector("Example Mail", tools = listOf(fake.connectorTool("search", readOnly = true), fake.connectorTool("send_message"))),
            fake.connector("Example Calendar", "needs_sign_in", message = "Sign in to Example Calendar on claude.ai."))
        web = fake.server()
        api = ProjectsApi(OkHttpClient()) { ServerConfig(if (down) "http://localhost:1" else "http://${web.hostName}:${web.port}", "test-token") }
        store = fresh()
    }
    @After fun tearDown() { web.close() }
    private fun fresh() = ConnectorsStore(api, ConnectorsCache(tmp.root)) { "example.com" }
    private val st get() = store.state.value.getValue("work")
    private fun row(name: String) = st.list!!.connectors.first { it.name == name }

    @Test fun `a switch moves at once, is sent once, and says when it counts`() = runBlocking {
        store.load("work")
        fake.delays["PATCH $path/Example_Mail"] = 300
        val a = async(Dispatchers.IO) { store.set("work", "Example_Mail", false) }
        eventually { "Example_Mail" in st.moving }
        assertFalse(st.isOn(row("Example Mail")))
        assertNull("a second tap while it is on its way does nothing", store.set("work", "Example_Mail", true))
        assertEquals(false, a.await())
        assertEquals("off counts at once", ConnectorState.Off, row("Example Mail").state)
        assertEquals("on counts from the next message", true, store.set("work", "Example_Mail", true))
        assertEquals(listOf("""{"on":false}""", """{"on":true}"""), fake.bodies.map { it.toString() })
    }

    @Test fun `a refused switch goes back and says why`() = runBlocking {
        store.load("work"); fake.failNext("PATCH $path/Example_Mail", 403, "forbidden", "Only a person can do that.")
        assertNull(store.set("work", "Example_Mail", false))
        assertTrue(st.isOn(row("Example Mail"))); assertEquals("Only a person can do that.", st.problem); assertTrue("the server answered", st.live)
    }

    @Test fun `a list that was on its way before a switch does not put it back`() = runBlocking {
        store.load("work")
        fake.delays["GET $path"] = 600
        val before = fake.requests.size
        // The fake reads its list after the wait, so hold the old one: the switch is put back on the server behind the phone's back.
        val l = launch(Dispatchers.IO) { store.load("work") }
        eventually { fake.requests.size > before }
        store.set("work", "Example_Mail", false)
        fake.connectors["work"]!![0] = fake.connector("Example Mail")
        l.join()
        assertFalse(st.isOn(row("Example Mail")))
    }

    @Test fun `the default for new connectors changes every row that follows it, and only those`() = runBlocking {
        fake.connectors["work"]!! += fake.connector("Example Notes", "off", on = false); fake.connectorsFollow += "work/Example_Notes"
        store.load("work"); assertEquals(false, st.newOn)
        assertTrue(store.setNew("work", true)); assertEquals("""{"newConnectors":"on"}""", fake.bodies.last().toString())
        assertEquals(true, st.newOn); assertNull(st.newMoving); assertTrue(st.isOn(row("Example Notes"))); assertEquals("no second question", 1, fake.requests.count { it == "GET $path" })
        store.set("work", "Example_Mail", false)
        assertFalse(store.setNew("work", false)); assertFalse(st.isOn(row("Example Mail"))); assertFalse(st.isOn(row("Example Notes"))); assertTrue(st.isOn(row("Example Calendar")))
        assertEquals("kept on the phone too", false, fresh().also { down = true; it.load("work") }.state.value.getValue("work").newOn)
    }
    @Test fun `one set here goes back to the default - sent once, and it changes with the default again`() = runBlocking {
        fake.features["connectorDefault"] = 1; store.load("work"); assertEquals(false, row("Example Mail").followsDefault)
        fake.delays["PATCH $path/Example_Mail"] = 300
        val a = async(Dispatchers.IO) { store.follow("work", "Example_Mail") }
        eventually { "Example_Mail" in st.moving }; assertFalse("the default is off", st.isOn(row("Example Mail"))); assertNull("one at a time", store.follow("work", "Example_Mail"))
        assertEquals("off counts at once", false, a.await()); assertEquals(listOf("""{"followsDefault":true}"""), fake.bodies.map { it.toString() })
        assertEquals(true, row("Example Mail").followsDefault); assertFalse(st.isOn(row("Example Mail"))); assertEquals(false, row("Example Calendar").followsDefault)
        store.setNew("work", true); assertTrue(st.isOn(row("Example Mail")))
        store.set("work", "Example_Mail", false); assertEquals(false, row("Example Mail").followsDefault)
        assertEquals("switched on by it: from the next message", true, store.follow("work", "Example_Mail"))
        assertEquals("kept on the phone too", true, fresh().also { down = true; it.load("work") }.state.value.getValue("work").one("Example_Mail")!!.followsDefault)
    }
    @Test fun `a blocked one that goes back to on is not said to work from the next message`() = runBlocking {
        fake.features["connectorDefault"] = 1; fake.connectorsNew["work"] = "on"
        fake.connectors["work"]!!.add(fake.connector("Example Board", "blocked", on = false)); store.load("work")
        assertEquals(false, store.follow("work", "Example_Board")); assertTrue(st.isOn(row("Example Board")))
    }
    @Test fun `a refused way back leaves it as it was and says why, and offline nothing is sent`() = runBlocking {
        store.load("work"); fake.failNext("PATCH $path/Example_Mail", 403, "forbidden", "Only a person can do that.")
        assertNull(store.follow("work", "Example_Mail")); assertTrue(st.isOn(row("Example Mail"))); assertEquals(false, row("Example Mail").followsDefault); assertEquals("Only a person can do that.", st.problem)
        down = true; store = fresh(); store.load("work"); val sent = fake.requests.size; assertNull(store.follow("work", "Example_Mail")); assertEquals(sent, fake.requests.size)
    }
    @Test fun `the main switch - off empties the page at once, on brings every choice back`() = runBlocking {
        fake.access["work"] = fake.accessOf("work", emptyList())
        store.load("work"); store.set("work", "Example_Mail", false); assertTrue(st.used)
        val seen = java.util.concurrent.CopyOnWriteArrayList<Boolean>(); val w = launch(Dispatchers.Unconfined) { store.state.collect { m -> m["work"]?.let { seen += it.used } } }
        store.use("work", false); w.cancel()
        assertTrue(fake.bodies.any { it.toString() == """{"accountConnectors":false}""" })
        assertFalse(st.used); assertNull(st.useMoving); assertEquals("account_connectors_off", st.list!!.reason); assertTrue(st.list!!.connectors.isEmpty()); assertTrue(st.live)
        assertEquals("it moves once and stays", listOf(true, false), seen.fold(emptyList<Boolean>()) { a, b -> if (a.lastOrNull() == b) a else a + b })
        store.use("work", true); assertTrue(st.used); assertFalse(st.isOn(row("Example Mail"))); assertTrue(st.isOn(row("Example Calendar")))
    }
    @Test fun `a refused main switch goes back and says why, and offline it does nothing`() = runBlocking {
        store.load("work"); fake.failNext("PATCH /api/profiles/work/access", 403, "forbidden", "Only a person can do that.")
        store.use("work", false); assertTrue(st.used); assertNull(st.useMoving); assertEquals("Only a person can do that.", st.problem); assertEquals(2, st.list!!.connectors.size); assertTrue(st.live)
        down = true; store = fresh(); store.load("work"); val sent = fake.requests.size
        store.use("work", false); assertTrue(st.used); assertEquals(sent, fake.requests.size)
    }
    @Test fun `what the page of a connector shows can be used at once`() = runBlocking {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val w = launch(Dispatchers.Unconfined) { store.state.collect { m -> m["work"]?.takeIf { it.one("Example_Calendar") != null }?.let { seen += it.live } } }
        store.open("work", "Example_Calendar"); w.cancel()
        assertTrue(seen.isNotEmpty() && seen.all { it })
    }
    @Test fun `a refused default goes back and says why`() = runBlocking {
        store.load("work"); fake.failNext("PATCH $path", 403, "forbidden", "Only a person can do that.")
        assertFalse(store.setNew("work", true)); assertEquals(false, st.newOn); assertEquals("Only a person can do that.", st.problem); assertTrue(st.live)
    }

    @Test fun `offline shows the last list and changes nothing`() = runBlocking {
        store.load("work"); store.open("work", "Example_Mail"); val sent = fake.requests.size
        down = true; store = fresh(); store.load("work")
        assertEquals(listOf("Example Mail", "Example Calendar"), st.list!!.connectors.map { it.name }); assertEquals(2, st.one("Example_Mail")!!.tools!!.size)
        assertTrue(st.offline); assertFalse(st.live)
        assertNull(store.set("work", "Example_Mail", false)); assertNull(store.signIn("work", "Example_Calendar")); assertFalse(store.always("work", "Example_Mail", "send_message", true))
        assertEquals(sent, fake.requests.size)
        down = false; store.load("work"); assertTrue(st.live); assertFalse(st.offline); assertNull(st.problem)
    }

    @Test fun `the copy of one profile is not another's`() = runBlocking {
        store.load("work"); down = true; store = fresh(); store.load("personal")
        assertNull(store.state.value["personal"]!!.list)
    }

    @Test fun `sign in gives only a claude_ai address, and says so when it is another`() = runBlocking {
        store.load("work")
        assertEquals("https://claude.ai/settings/connectors", store.signIn("work", "Example_Calendar")); assertNull(st.problem)
        fake.signInUrl = "https://example.com/claude.ai"
        assertNull(store.signIn("work", "Example_Calendar")); assertEquals(ConnectorLogic.NOT_OPENED, st.problem)
        fake.failNext("POST $path/Example_Calendar/sign-in", 502, "no_link", "Claude gave no sign-in link.")
        assertNull(store.signIn("work", "Example_Calendar")); assertEquals("Claude gave no sign-in link.", st.problem)
    }

    @Test fun `a check says what came of it and the row follows`() = runBlocking {
        store.load("work")
        assertEquals("Example Calendar is ready, with 9 tools.", store.check("work", "Example_Calendar"))
        assertEquals(ConnectorState.Ready, row("Example Calendar").state); assertFalse(st.one("Example_Calendar")!!.canSignIn)
    }

    @Test fun `always allow and asking again send the exact tool`() = runBlocking {
        store.load("work"); store.open("work", "Example_Mail")
        assertTrue(store.always("work", "Example_Mail", "send_message", true)); assertTrue(st.one("Example_Mail")!!.tools!![1].always)
        assertTrue(store.always("work", "Example_Mail", "send_message", false)); assertFalse(st.one("Example_Mail")!!.tools!![1].always)
        assertEquals(listOf("""{"tool":"send_message","allow":true}""", """{"tool":"send_message","allow":false}"""), fake.bodies.map { it.toString() })
        fake.failNext("PUT $path/Example_Mail/always", 409, "conflict", "This one always asks.")
        assertFalse(store.always("work", "Example_Mail", "send_message", true)); assertEquals("This one always asks.", st.problem)
    }

    @Test fun `off for the profile - turning them on asks for that and reads the list`() = runBlocking {
        fake.connectorsOff["work"] = "account_connectors_off" to "Connectors are off in this profile."
        fake.access["work"] = fake.accessOf("work", emptyList())
        store.load("work"); assertFalse(st.list!!.available); assertEquals("account_connectors_off", st.list!!.reason)
        store.use("work", true)
        assertEquals(listOf("""{"accountConnectors":true}"""), fake.bodies.map { it.toString() }); assertEquals(2, st.list!!.connectors.size)
    }

    @Test fun `two connectors with one id share the switch and both stay`() = runBlocking {
        fake.connectors["work"] = mutableListOf(fake.connector("Example+Notes", id = "Example_Notes"), fake.connector("Example Notes", id = "Example_Notes"))
        store.load("work"); store.set("work", "Example_Notes", false)
        assertEquals(listOf("Example+Notes", "Example Notes"), st.list!!.connectors.map { it.name }); assertTrue(st.list!!.connectors.none { it.on })
        fake.features["connectorDefault"] = 1; store.follow("work", "Example_Notes"); assertTrue("the way back too", st.list!!.connectors.all { it.followsDefault == true })
    }
}
