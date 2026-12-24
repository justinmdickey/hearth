package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ProjectsCache
import dev.dickey.hearth.data.ProjectsRepository
import dev.dickey.hearth.eventually
import dev.dickey.hearth.model.CheckStatus
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.ProjectState
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.ChatParse
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.ProfilesApi
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/** Projects, part 1: the objects as the contract writes them, every REST call against the fake server, the list kept fresh by pushes, the copy on disk. */
class ProjectsDataTest {
    private val fake = FakeProjects()
    private val server = fake.server()
    private val cfg = ServerConfig(server.url("/").toString().trimEnd('/'), "test-token")
    private val api = ProjectsApi(OkHttpClient()) { cfg }
    private val info = ProfilesApi(OkHttpClient()) { cfg }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 64)
    private val connected = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    private val dir = File(System.getProperty("java.io.tmpdir"), "hearth-projects-test-${System.nanoTime()}")
    @Volatile private var profile: String? = "personal"
    private fun repo(cache: ProjectsCache? = ProjectsCache(dir)) = ProjectsRepository(api, { info.serverInfo().features }, { profile }, cache, frames, connected, scope).also { listening() }

    /** The repository listens from another thread: a push or a connect sent before it listens would be lost, as no real one is. */
    private fun listening() { val end = System.currentTimeMillis() + 5_000; while ((frames.subscriptionCount.value == 0 || connected.subscriptionCount.value == 0) && System.currentTimeMillis() < end) Thread.sleep(5) }

    @After fun tearDown() { scope.cancel(); runCatching { server.close() }; dir.deleteRecursively() }

    private fun push(change: String, project: JsonObject, seq: Long? = null) = frames.tryEmit(Frame("projects.changed", null, null, buildJsonObject {
        put("v", 1); seq?.let { put("seq", it) }; put("type", "projects.changed"); put("change", change); put("projectId", project["id"]!!); put("profile", project["profile"]!!); put("project", project)
    }))
    private fun with(o: JsonObject, vararg f: Pair<String, Any>) = JsonObject(o + f.associate { (k, v) -> k to when (v) { is Long -> JsonPrimitive(v); is Int -> JsonPrimitive(v); is Boolean -> JsonPrimitive(v); is JsonObject -> v; else -> JsonPrimitive(v.toString()) } })

    // ---- objects

    @Test fun `a project is read the way the contract writes it`() {
        val p = ProjectParse.project(parseObject("""{"id":"p_1","profile":"personal","name":"Soda tracker","slug":"soda-tracker","folder":"/x/soda-tracker","folderLabel":"Personal / soda-tracker",
            "archived":false,"createdAt":1798000000000,"updatedAt":1798003600000,"state":"ready_to_ship","stateSince":1798003600000,"stateDetail":null,"lastWorkedAt":1798003600000,
            "lastChatId":"c9","chatCount":3,"model":{"provider":"claude-code","modelId":"sonnet"},
            "repo":{"source":"github","fullName":"sam/soda-tracker","private":true,"url":"https://example.com/sam/soda-tracker","defaultBranch":"main"},"clone":null,
            "changes":{"files":5,"additions":212,"deletions":40,"untracked":1,"at":1798003600000},"checks":{"status":"passed","source":"command","summary":"42 tests · 2 min","at":1798003500000},
            "lastShipped":{"version":"1.4.0","at":1797000000000},"ship":null,"agents":{"exists":true,"version":"9f2c","lines":64}}"""))!!
        assertEquals("Soda tracker", p.name); assertEquals(ProjectState.ReadyToShip, p.state); assertEquals(5, p.changes?.files); assertEquals(212, p.changes?.additions)
        assertEquals(CheckStatus.Passed, p.checks.status); assertEquals("42 tests · 2 min", p.checks.summary); assertEquals("1.4.0", p.lastShipped?.version)
        assertEquals("sam/soda-tracker", p.repo?.fullName); assertTrue(p.repo!!.private); assertEquals("sonnet", p.model?.modelId); assertEquals(64, p.agents.lines); assertEquals("9f2c", p.agents.version)
        assertNull(p.clone); assertNull(p.ship); assertEquals("c9", p.lastChatId)
    }

    @Test fun `missing and unknown values take the quiet reading, never passed`() {
        val p = ProjectParse.project(parseObject("""{"id":"p","name":"","state":"something_new","checks":{"status":"mostly_fine"},"extra":{"a":1}}"""))!!
        assertEquals("Project", p.name); assertEquals(ProjectState.Idle, p.state); assertEquals(CheckStatus.Unknown, p.checks.status); assertNull(p.changes); assertEquals("none", p.agents.version)
        assertEquals(CheckStatus.Unknown, ProjectParse.project(parseObject("""{"id":"p","name":"n"}"""))!!.checks.status)
        assertNull(ProjectParse.project(parseObject("""{"name":"no id"}""")))
        assertEquals("unknown", ProjectParse.ship(parseObject("""{"id":"s"}"""))!!.status)
        assertFalse(ProjectParse.ship(parseObject("""{"id":"s","status":"finished"}"""))!!.done)
    }

    @Test fun `a chat says its project, engine and the session to attach to`() {
        val plain = ChatParse.chat(parseObject("""{"id":"c1","title":"t"}"""))!!
        assertNull(plain.projectId); assertEquals("c1", plain.sessionId); assertNull(plain.engine)
        val moved = ChatParse.chat(parseObject("""{"id":"c1","title":"t","projectId":"p_1","engine":"durable","sessionId":"b2","engineSwitches":1}"""))!!
        assertEquals("p_1", moved.projectId); assertEquals("b2", moved.sessionId); assertEquals("durable", moved.engine); assertEquals(1, moved.engineSwitches)
    }

    @Test fun `features are read from server-info and an old server has none`() = runBlocking {
        val f = info.serverInfo().features
        assertTrue(f.projects && f.ship && f.handoff && f.perChatModel && f.profileAccess && f.projectsReady)
        fake.features["ship"] = 0; fake.projectsReady = false
        val g = info.serverInfo().features
        assertFalse(g.ship); assertFalse(g.projectsReady); assertNotNull(g.projectsReason)
        fake.enabled = false
        assertEquals(ServerFeatures.None, info.serverInfo().features)
    }

    // ---- calls

    @Test fun `list, page, rename, archive and restore`() = runBlocking {
        fake.project("p_1", "Soda tracker", chatCount = 1); fake.project("p_2", "Weather wall", profile = "work"); fake.project("p_3", "Old idea", archived = true)
        fake.chat("c1", "One-page layout", project = "p_1"); fake.chat("c2", "Plain chat")
        assertEquals(listOf("p_1"), api.list("personal").map { it.id })
        assertEquals(listOf("p_3"), api.list("personal", archived = true).map { it.id })
        val d = api.get("p_1")
        assertEquals(listOf("c1"), d.chats.map { it.id }); assertEquals("p_1", d.chats[0].projectId); assertEquals("main", d.git?.branch)
        assertEquals("Fizz log", api.patch("p_1", name = "Fizz log").name)
        assertTrue(api.patch("p_1", archived = true).archived)
        assertFalse(api.patch("p_1", archived = false).archived)
        assertTrue(fake.requests.contains("GET /api/projects?profile=personal&archived=1"))
    }

    @Test fun `server errors come back as the server's plain sentence with its code`() = runBlocking {
        try { api.get("nope"); fail() } catch (e: ProjectsException) { assertEquals("not_found", e.code); assertEquals(404, e.status); assertEquals("That project is no longer on the server.", e.message) }
        fake.project("p_1", "Soda tracker")
        fake.failNext("PATCH /api/projects/p_1", 409, "busy", "A run is live in this project. Wait for it to finish.")
        try { api.patch("p_1", archived = true); fail() } catch (e: ProjectsException) { assertEquals("busy", e.code); assertEquals("A run is live in this project. Wait for it to finish.", e.message) }
        try { api.createEmpty("personal", "Soda tracker"); fail() } catch (e: ProjectsException) { assertTrue(e.conflict) }
        fake.failOnce["GET /api/projects/p_1"] = 500 to JsonObject(emptyMap())
        try { api.get("p_1"); fail() } catch (e: ProjectsException) { assertEquals("The server had a problem. Try again.", e.message) }
    }

    @Test fun `an unreachable server is offline, with what to do`() = runBlocking {
        val dead = ProjectsApi(OkHttpClient()) { ServerConfig("http://localhost:1", "t") }
        try { dead.list("personal"); fail() } catch (e: ProjectsException) { assertTrue(e.offline); assertTrue(e.message!!.contains("try again")) }
    }

    @Test fun `saving AGENTS_md with a stale version is refused and hands back the server's text`() = runBlocking {
        fake.project("p_1", "Soda tracker")
        assertFalse(api.agents("p_1").exists); assertEquals("none", api.agents("p_1").version)
        val saved = api.saveAgents("p_1", "# Soda\n", "none")
        assertTrue(saved.exists); assertEquals(2, saved.lines)
        fake.writeAgents("p_1", "# Soda\nBuilt with care.\n")
        try { api.saveAgents("p_1", "# Mine\n", saved.version); fail() } catch (e: ProjectsException) {
            assertTrue(e.conflict)
            val cur = ProjectParse.agents(e.body?.get("current") as? JsonObject)!!
            assertEquals("# Soda\nBuilt with care.\n", cur.text); assertEquals(fake.agentsVersion("p_1"), cur.version)
        }
        try { api.saveAgents("p_1", "x".repeat(200_001), fake.agentsVersion("p_1")); fail() } catch (e: ProjectsException) { assertEquals("too_large", e.code) }
    }

    // ---- the list on the phone

    @Test fun `an old server means no projects at all`() = runBlocking {
        fake.enabled = false
        val r = repo()
        assertTrue(r.refresh())
        assertFalse(r.state.value.available); assertTrue(r.state.value.loaded); assertTrue(r.state.value.projects.isEmpty())
        assertFalse(fake.requests.any { it.startsWith("GET /api/projects") })
    }

    @Test fun `the list loads on connect and follows pushes`() = runBlocking {
        fake.project("p_1", "Soda tracker"); fake.project("p_3", "Old idea", archived = true)
        val r = repo()
        connected.emit(1)
        eventually(what = "the list, from the server") { r.state.value.let { it.projects.size == 1 && it.available && !it.saved } }
        push("created", fake.project("p_2", "Weather wall", state = "cloning", clonePercent = 10, files = null))
        // The order of the held list is not promised (a re-read gives the server's); the screens sort it themselves.
        eventually(what = "the new project") { r.state.value.projects.map { it.id }.toSet() == setOf("p_2", "p_1") }
        // The server holds what it pushes, so a re-read that lands between two pushes says the same thing.
        fake.projects["p_1"] = with(fake.projects["p_1"]!!, "state" to "working", "updatedAt" to 1_798_003_700_000)
        push("state", fake.projects["p_1"]!!)
        eventually(what = "working") { r.state.value.byId("p_1")?.state == ProjectState.Working }
        fake.projects["p_1"] = with(fake.projects["p_1"]!!, "archived" to true, "updatedAt" to 1_798_003_800_000)
        push("archived", fake.projects["p_1"]!!)
        eventually(what = "archived leaves the list") { r.state.value.projects.none { it.id == "p_1" } }
    }

    @Test fun `an older push never undoes a newer state`() = runBlocking {
        val base = fake.project("p_1", "Soda tracker", state = "working", updatedAt = 1_798_003_700_000)
        val r = repo(); r.refresh()
        // by clock
        push("state", with(base, "state" to "ready_to_ship", "updatedAt" to 1_798_003_900_000))
        eventually(what = "ready") { r.state.value.byId("p_1")?.state == ProjectState.ReadyToShip }
        push("state", with(base, "state" to "working", "updatedAt" to 1_798_003_800_000))
        // by frame number, with equal clocks
        push("checks", with(base, "state" to "needs_you", "updatedAt" to 1_798_003_900_000), seq = 12)
        eventually(what = "needs you") { r.state.value.byId("p_1")?.state == ProjectState.NeedsYou }
        push("checks", with(base, "state" to "idle", "updatedAt" to 1_798_003_900_000), seq = 11)
        push("created", fake.project("p_9", "Marker"))
        eventually(what = "the marker") { r.state.value.byId("p_9") != null }
        assertEquals(ProjectState.NeedsYou, r.state.value.byId("p_1")?.state)
    }

    @Test fun `a push for another profile is not shown`() = runBlocking {
        fake.project("p_1", "Soda tracker")
        val r = repo(); r.refresh()
        push("created", fake.project("p_w", "Work thing", profile = "work")); push("created", fake.project("p_9", "Marker"))
        eventually(what = "the marker") { r.state.value.byId("p_9") != null }
        assertNull(r.state.value.byId("p_w"))
    }

    private fun pushShip(run: JsonObject) = frames.tryEmit(Frame("projects.ship", null, null, buildJsonObject { put("type", "projects.ship"); put("projectId", "p_1"); put("profile", "personal"); put("ship", run) }))
    private fun steps(r: ProjectsRepository) = r.state.value.byId("p_1")?.ship?.steps?.map { it.title + " " + it.status }

    @Test fun `the steps of a ship stay when its project changes, and are asked for when they were never told`() = runBlocking {
        val one = fake.shipRun("s1", steps = arrayOf("Merge" to "running", "Publish" to "pending"))
        val p = fake.project("p_1", "Soda tracker", state = "working", ship = one)
        val r = repo(); r.refresh()
        eventually(what = "the steps of a ship that was going on already") { steps(r) == listOf("Merge running", "Publish pending") }
        val two = fake.shipRun("s1", steps = arrayOf("Merge" to "done", "Publish" to "running")); fake.ships["p_1"] = two; pushShip(two)
        eventually(what = "the next step") { steps(r) == listOf("Merge done", "Publish running") }
        val asked = fake.requests.count { it.endsWith("/p_1/ship") }
        push("changes", fake.brief(with(p, "stateDetail" to "one more file"))); push("created", fake.project("p_9", "Marker"))
        eventually(what = "the marker") { r.state.value.byId("p_9") != null }
        assertEquals("one more file", r.state.value.byId("p_1")!!.stateDetail)
        assertEquals(listOf("Merge done", "Publish running"), steps(r)); assertEquals("nothing had to be asked", asked, fake.requests.count { it.endsWith("/p_1/ship") })
        // Away while it failed: the list tells the end, the steps are asked for.
        val end = fake.shipRun("s1", status = "failed", steps = arrayOf("Merge" to "done", "Publish" to "failed"), message = "Step 2 failed: Publish.", finishedAt = 1_798_003_900_000)
        fake.project("p_1", "Soda tracker", state = "needs_you", detail = "ship_failed", ship = end)
        connected.tryEmit(2)
        eventually(what = "how it ended") { r.state.value.byId("p_1")!!.ship!!.let { it.status == "failed" && it.message != null } && steps(r) == listOf("Merge done", "Publish failed") }
        // The next run is another one: the old steps are not its steps.
        assertTrue(ProjectParse.ship(end)!!.told(ProjectParse.project(fake.brief(fake.project("p_2", "X", ship = fake.shipRun("s2"))))!!.ship)!!.steps.isEmpty())
    }

    @Test fun `after a reconnect the frame numbers start again`() = runBlocking {
        val base = fake.project("p_1", "Soda tracker", state = "working", updatedAt = 1_798_003_700_000)
        val r = repo(); r.refresh()
        push("state", with(base, "state" to "needs_you"), seq = 40)
        eventually(what = "needs you") { r.state.value.byId("p_1")?.state == ProjectState.NeedsYou }
        val lists = fake.requests.count { it.startsWith("GET /api/projects") }
        connected.tryEmit(2); eventually(what = "read again") { fake.requests.count { it.startsWith("GET /api/projects") } > lists && r.state.value.byId("p_1")?.state == ProjectState.Working }
        push("state", with(base, "state" to "ready_to_ship"), seq = 3)
        eventually(what = "ready") { r.state.value.byId("p_1")?.state == ProjectState.ReadyToShip }
    }

    @Test fun `ship news moves forward only`() = runBlocking {
        fake.project("p_1", "Soda tracker", state = "working")
        val r = repo(); r.refresh()
        r.applyShip("p_1", ProjectParse.ship(fake.shipRun(status = "running", steps = arrayOf("Merge" to "running")))!!)
        assertTrue(r.state.value.byId("p_1")!!.ship!!.running)
        r.applyShip("p_1", ProjectParse.ship(fake.shipRun(status = "done", steps = arrayOf("Merge" to "done"), finishedAt = 1_798_003_900_000))!!)
        r.applyShip("p_1", ProjectParse.ship(fake.shipRun(status = "running", steps = arrayOf("Merge" to "running")))!!)
        assertEquals("done", r.state.value.byId("p_1")!!.ship!!.status)
    }

    @Test fun `the saved copy opens offline and says so`() = runBlocking {
        fake.project("p_1", "Soda tracker", state = "ready_to_ship", files = 5, checks = "passed")
        val first = repo(); assertTrue(first.refresh())
        server.close()
        val again = repo()
        again.restore()
        val s = again.state.value
        assertTrue(s.available); assertTrue(s.saved); assertEquals("Soda tracker", s.projects.single().name); assertEquals(ProjectState.ReadyToShip, s.projects.single().state)
        assertFalse(again.refresh())
        assertEquals(1, again.state.value.projects.size); assertNotNull(again.state.value.problem)
    }

    @Test fun `a list that could not be read is not a server without projects, and not an empty list`() = runBlocking {
        fake.project("p_1", "Soda tracker"); fake.project("p_2", "Work thing", profile = "work")
        val r = repo(cache = null)
        fake.failNext("GET /api/projects", 503, "down", "The server is resting.")
        assertFalse(r.refresh())
        r.state.value.let { assertTrue(it.available); assertFalse(it.loaded); assertEquals("The server is resting.", it.problem) }
        assertTrue(r.refresh())
        r.state.value.let { assertTrue(it.loaded); assertNull(it.problem); assertEquals(listOf("p_1"), it.projects.map { p -> p.id }) }
        // Another profile that cannot be read: still projects, none of the first one.
        profile = "work"; fake.failNext("GET /api/projects", 503, "down", "The server is resting.")
        assertFalse(r.reload())
        r.state.value.let { assertTrue(it.available); assertFalse(it.loaded); assertEquals("work", it.profile); assertTrue(it.projects.isEmpty()) }
    }

    @Test fun `switching profile shows nothing of the other one`() = runBlocking {
        fake.project("p_1", "Soda tracker"); fake.project("p_2", "Work thing", profile = "work")
        val r = repo(); r.refresh()
        assertEquals(listOf("p_1"), r.state.value.projects.map { it.id })
        profile = "work"; r.reload()
        assertEquals(listOf("p_2"), r.state.value.projects.map { it.id }); assertEquals("work", r.state.value.profile)
    }

    @Test fun `archive and restore from the phone`() = runBlocking {
        fake.project("p_1", "Soda tracker")
        val r = repo(); r.refresh()
        assertNull(r.setArchived("p_1", true))
        assertTrue(r.state.value.projects.isEmpty())
        assertNull(r.loadArchived()); assertEquals(listOf("p_1"), r.state.value.archived?.map { it.id })
        assertNull(r.setArchived("p_1", false))
        assertEquals(listOf("p_1"), r.state.value.projects.map { it.id }); assertTrue(r.state.value.archived!!.isEmpty())
        fake.failNext("PATCH /api/projects/p_1", 409, "busy", "A run is live in this project. Wait for it to finish.")
        assertEquals("A run is live in this project. Wait for it to finish.", r.setArchived("p_1", true))
        assertEquals(1, r.state.value.projects.size)
    }
}
