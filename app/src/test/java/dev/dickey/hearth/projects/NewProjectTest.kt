package dev.dickey.hearth.projects

import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ProjectsRepository
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.projects.AddRepoController
import dev.dickey.hearth.feature.projects.MakeProjectController
import dev.dickey.hearth.model.ProjectState
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.ProfilesApi
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Projects, part 3: adding a repo and making a project from a chat, against the fake server, with every refusal. */
class NewProjectTest {
    private val fake = FakeProjects()
    private val server = fake.server()
    private val cfg = ServerConfig(server.url("/").toString().trimEnd('/'), "test-token")
    private val api = ProjectsApi(OkHttpClient()) { cfg }
    private val info = ProfilesApi(OkHttpClient()) { cfg }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val repo = ProjectsRepository(api, { info.serverInfo().features }, { "personal" }, null, MutableSharedFlow<Frame>(extraBufferCapacity = 8), MutableSharedFlow<Int>(extraBufferCapacity = 8), scope)

    @After fun tearDown() { scope.cancel(); runCatching { server.close() } }

    private fun repos() {
        fake.repoSources.add(buildJsonObject { put("id", "github"); put("name", "GitHub"); put("status", "ok"); put("account", "sam") })
        fake.repoSources.add(buildJsonObject { put("id", "forgejo"); put("name", "Forgejo"); put("status", "not_signed_in"); put("account", JsonNull); put("message", "Not signed in for Personal") })
        for ((n, private) in listOf("weather-wall" to true, "tide-clock" to false, "garden-cam" to true)) fake.repos.add(buildJsonObject {
            put("source", "github"); put("fullName", "sam/$n"); put("name", n); put("private", private); put("updatedAt", 1_798_000_000_000); put("defaultBranch", "main"); put("projectId", JsonNull)
        })
    }
    private fun adder(pause: Long = 0) = AddRepoController(api, repo, "personal", "Personal", scope, pauseMs = pause)

    @Test fun `the list loads, and typing searches on the server`() = runBlocking {
        repos(); repo.refresh()
        val c = adder(); c.start()
        eventually(what = "the first list") { c.state.value.searched && !c.state.value.loading }
        assertEquals(listOf("weather-wall", "tide-clock", "garden-cam"), c.state.value.repos.map { it.name })
        assertEquals(2, c.state.value.sources.size)
        c.query("tide")
        eventually(what = "the search") { c.state.value.repos.map { it.name } == listOf("tide-clock") }
        assertTrue(fake.requests.any { it.contains("/api/profiles/personal/repos") && it.contains("q=tide") })
        c.query("zzz")
        eventually(what = "no match") { c.state.value.repos.isEmpty() && !c.state.value.loading }
        assertNull(c.state.value.problem)
    }

    @Test fun `a slow answer to an older search never replaces a newer one`() = runBlocking {
        repos(); repo.refresh()
        val c = adder(); c.start()
        eventually(what = "the first list") { c.state.value.searched && !c.state.value.loading }
        fake.delays["GET /api/profiles/personal/repos"] = 300
        c.query("weather")
        Thread.sleep(60)
        fake.delays.clear()
        c.query("tide")
        eventually(what = "the newer search") { c.state.value.repos.map { it.name } == listOf("tide-clock") && !c.state.value.loading }
        Thread.sleep(400)
        assertEquals(listOf("tide-clock"), c.state.value.repos.map { it.name })
        assertEquals("tide", c.state.value.query)
    }

    @Test fun `a failed search says why, keeps what was typed, and can be tried again`() = runBlocking {
        repos(); repo.refresh()
        fake.failNext("GET /api/profiles/personal/repos", 502, "upstream_failed", "GitHub didn't answer. Try again in a moment.")
        val c = adder(); c.query("tide")
        eventually(what = "the failure") { c.state.value.problem != null }
        assertEquals("GitHub didn't answer. Try again in a moment.", c.state.value.problem); assertEquals("tide", c.state.value.query)
        c.retry()
        eventually(what = "the retry") { c.state.value.problem == null && c.state.value.repos.size == 1 }
    }

    @Test fun `adding a repo makes a downloading project at the top of the list`() = runBlocking {
        repos(); repo.refresh()
        val c = adder(); c.start()
        eventually { c.state.value.repos.isNotEmpty() }
        c.pick(c.state.value.repos.first())
        assertEquals("weather-wall", c.state.value.name)
        val p = c.add()
        assertNotNull(p); assertEquals(ProjectState.Cloning, p!!.state)
        assertEquals(p.id, repo.state.value.projects.first().id)
        val body = fake.bodies.last()
        assertEquals("sam/weather-wall", body.obj("repo")?.str("fullName")); assertEquals("github", body.obj("repo")?.str("source")); assertEquals("personal", body.str("profile"))
        assertNull("the repo's own name is not sent as a rename", body.str("name"))
        assertFalse(c.state.value.adding)
    }

    @Test fun `a refused add keeps the sheet as it was and says what to do`() = runBlocking {
        repos(); repo.refresh()
        val c = adder(); c.start()
        eventually { c.state.value.repos.isNotEmpty() }
        c.pick(c.state.value.repos.first()); c.name("Wall")
        fake.failNext("POST /api/projects", 403, "forbidden", "GitHub won't open weather-wall for Personal's sign-in.")
        assertNull(c.add())
        val s = c.state.value
        assertEquals("Wall", s.name); assertNotNull(s.picked); assertFalse(s.adding)
        assertTrue(s.addProblem!!.startsWith("GitHub won't open weather-wall")); assertTrue(s.addProblem!!.contains("Nothing was added"))
        assertTrue(repo.state.value.projects.isEmpty())
        // The same tap again works once the server allows it, with the typed name.
        val p = c.add(); assertEquals("Wall", p?.name)
    }

    @Test fun `offline on add says nothing was added`() = runBlocking {
        repos(); repo.refresh()
        val c = adder(); c.start()
        eventually { c.state.value.repos.isNotEmpty() }
        c.pick(c.state.value.repos.first())
        server.close()
        assertNull(c.add())
        assertTrue(c.state.value.addProblem!!.contains("Nothing was added")); assertNotNull(c.state.value.picked)
    }

    @Test fun `a name already taken is refused with the server's sentence`() = runBlocking {
        repos(); fake.project("p1", "weather-wall"); repo.refresh()
        val c = adder(); c.start()
        eventually { c.state.value.repos.isNotEmpty() }
        c.pick(c.state.value.repos.first())
        assertNull(c.add())
        assertEquals("A project called weather-wall already exists here.", c.state.value.addProblem)
    }

    // ---- make this a project

    @Test fun `the draft fills the sheet, and creating moves the chat into the project`() = runBlocking {
        repo.refresh()
        fake.chat("c1", "Recipe box idea")
        fake.drafts["c1"] = buildJsonObject {
            put("name", "Recipe box"); put("slug", "recipe-box"); put("folderLabel", "Personal / recipe-box"); put("agentsMd", "# Recipe box\n\nA page of recipes.\n"); put("drafted", "model")
            put("files", buildJsonObject { put("count", 3); put("complete", true) })
        }
        val c = MakeProjectController(api, repo, "c1", "Recipe box idea")
        assertTrue(c.state.value.drafting)
        c.draft()
        val s = c.state.value
        assertFalse(s.drafting); assertEquals("Recipe box", s.name); assertEquals("model", s.draft?.drafted); assertEquals(3, s.draft?.filesCount)
        c.files(true)
        val made = c.create()
        assertNotNull(made); assertEquals("Recipe box", made!!.project.name); assertEquals(made.project.id, made.chat?.projectId); assertNull(made.repoError)
        val body = fake.bodies.last()
        assertEquals("c1", body.str("fromChat")); assertEquals(false, body.bool("createRepo")); assertEquals(true, body.bool("copyFiles")); assertTrue(body.str("agentsMd")!!.startsWith("# Recipe box"))
        assertEquals(made.project.id, repo.state.value.projects.first().id)
    }

    @Test fun `a draft that fails is not a dead end`() = runBlocking {
        repo.refresh()
        fake.chat("c1", "Recipe box idea")
        fake.failNext("POST /api/chats/c1/project-draft", 500, "internal", "The server had a problem. Try again.")
        val c = MakeProjectController(api, repo, "c1", "Recipe box idea")
        c.draft()
        val s = c.state.value
        assertFalse(s.drafting); assertNotNull(s.draftProblem); assertEquals("Recipe box idea", s.name)
        assertTrue("a starter with the headings the server reads", s.agentsMd.contains("## How to ship"))
        c.name("Recipes")
        c.draft()   // try the draft again: the typed name stays
        assertEquals("Recipes", c.state.value.name); assertNull(c.state.value.draftProblem)
        assertNotNull(c.create())
    }

    @Test fun `the repo could not be made - the project still is, and the reason is passed on`() = runBlocking {
        repo.refresh()
        fake.chat("c1", "Recipe box idea"); fake.repoError = "GitHub is not signed in for Personal."
        val c = MakeProjectController(api, repo, "c1", "Recipe box idea")
        c.draft(); c.repo(true)
        val made = c.create()
        assertEquals("GitHub is not signed in for Personal.", made?.repoError)
        assertEquals(true, fake.bodies.last().bool("createRepo"))
        assertNull("copyFiles is not sent when the chat made no files", fake.bodies.last()["copyFiles"])
    }

    @Test fun `a refused create keeps the name and the text`() = runBlocking {
        repo.refresh()
        fake.chat("c1", "Recipe box idea"); fake.project("p1", "Recipe box idea")
        val c = MakeProjectController(api, repo, "c1", "Recipe box idea")
        c.draft()
        assertNull(c.create())
        val s = c.state.value
        assertTrue(s.problem!!.startsWith("A project called Recipe box idea already exists here.")); assertEquals("Recipe box idea", s.name); assertFalse(s.creating)
        c.name("Recipe box 2"); assertNull(c.state.value.problem)
        assertNotNull(c.create())
    }

    @Test fun `an empty name cannot be created`() = runBlocking {
        repo.refresh(); fake.chat("c1", "Idea")
        val c = MakeProjectController(api, repo, "c1", "Idea")
        c.draft(); c.name("   ")
        val before = fake.bodies.size
        assertNull(c.create()); assertEquals(before, fake.bodies.size)
    }

    // ---- part 12 of the contract: a failed download

    @Test fun `a failed download can be tried again or removed, and nothing else can be removed`() = runBlocking {
        fake.project("p1", "weather-wall", state = "needs_you", detail = "clone_failed", repo = "sam/weather-wall", cloneFailed = "The connection dropped part way. Nothing was downloaded.")
        fake.project("p2", "Soda tracker")
        repo.refresh()
        assertNull(repo.retryClone("p1"))
        assertEquals(ProjectState.Cloning, repo.state.value.byId("p1")?.state)
        // Now it is downloading again: the server refuses to remove it, and the app says so.
        assertNotNull(repo.remove("p1"))
        fake.project("p1", "weather-wall", state = "needs_you", detail = "clone_failed", repo = "sam/weather-wall", cloneFailed = "The connection dropped part way.", updatedAt = 1_798_003_700_000)
        assertNull(repo.remove("p1"))
        assertNull(repo.state.value.byId("p1"))
        assertEquals("Only a project whose download never finished can be removed. Archive it instead.", repo.remove("p2"))
        assertNotNull(repo.state.value.byId("p2"))
    }
}
