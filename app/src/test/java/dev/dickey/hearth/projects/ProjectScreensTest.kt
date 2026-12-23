package dev.dickey.hearth.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.projects.AddRepoActions
import dev.dickey.hearth.feature.projects.AddRepoContent
import dev.dickey.hearth.feature.projects.AddRepoUi
import dev.dickey.hearth.feature.projects.AllProjectsPage
import dev.dickey.hearth.feature.projects.ArchivedProjectsPage
import dev.dickey.hearth.feature.projects.Doc
import dev.dickey.hearth.feature.projects.DocEditorPage
import dev.dickey.hearth.feature.projects.DocState
import dev.dickey.hearth.feature.projects.MakeProjectActions
import dev.dickey.hearth.feature.projects.MakeProjectContent
import dev.dickey.hearth.feature.projects.MakeProjectUi
import dev.dickey.hearth.feature.projects.NewProjectContent
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.feature.projects.ProjectPage
import dev.dickey.hearth.feature.projects.ProjectPageActions
import dev.dickey.hearth.feature.projects.ProjectPageUi
import dev.dickey.hearth.feature.shell.DrawerActions
import dev.dickey.hearth.feature.shell.DrawerPanel
import dev.dickey.hearth.feature.shell.DrawerProjects
import dev.dickey.hearth.model.GitInfo
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectDraft
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.RepoItem
import dev.dickey.hearth.model.RepoSource
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneId

/** Projects, parts 2 and 3 on screen: the side menu, the project page, the editor, the new-project sheets. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class ProjectScreensTest {
    @get:Rule val rule = createComposeRule()
    private val fake = FakeProjects()
    private val at = 1_798_003_600_000L
    private val today = java.time.Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate()
    private fun p(o: JsonObject): Project = ProjectParse.project(o)!!
    private var theme by mutableStateOf(ThemeChoice.Dark)

    private fun show(width: Int = 360, height: Int = 780, content: @Composable () -> Unit) {
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(width.dp, height.dp).background(Hearth.colors.background)) { content() } } }
    }
    private fun gone(text: String) = assertEquals("\"$text\" is not shown", 0, rule.onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().size)
    /** Both themes of what is on screen now. */
    private fun shoot(name: String) {
        theme = ThemeChoice.Dark; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/projects/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/projects/$name-light.png", RoborazziOptions())
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }

    private val ship = fake.shipRun("s1", "0.9.0", "running", "Check it" to "done", "Name it" to "running", "Send it" to "pending")
    private val projects by lazy {
        listOf(
            p(fake.project("p1", "Soda tracker", state = "ready_to_ship", files = 5, additions = 212, deletions = 40, checks = "passed", checksSummary = "42 tests · 2 min", shipped = "1.3.2", lastChatId = "c1", agentsLines = 64, repo = "sam/soda-tracker", chatCount = 3)),
            p(fake.project("p2", "Garden cam", state = "needs_you", detail = "approval", lastChatId = "c2")),
            p(fake.project("p3", "Tide clock for the hallway with a very long name", state = "working", stateSince = at - 4 * 60_000, lastChatId = "c3")),
            p(fake.project("p4", "weather-wall", state = "cloning", clonePercent = 45, repo = "sam/weather-wall")),
            p(fake.project("p5", "Recipe box", lastWorkedAt = at - 3 * 24 * 3_600_000L, files = 2, lastChatId = "c5")),
            p(fake.project("p6", "Week planner", state = "working", ship = ship, lastChatId = "c6")),
            p(fake.project("p7", "Bird log", shipped = "2.0.1", lastChatId = "c7")),
        )
    }
    private val chats = listOf(
        ChatSummary("k1", "Dinner ideas for Friday", lastAt = at - 3_600_000), ChatSummary("k2", "Why is the sky blue", lastAt = at - 30 * 3_600_000L, unread = true),
    )

    @Test fun `side menu - projects above plain chats, five at most, most urgent first`() {
        val ordered = ProjectLogic.order(projects)
        var opened: String? = null; var all = false; var fresh = false
        show { DrawerPanel(chats, "k1", 1, true, DrawerActions(), today = today, projects = DrawerProjects(ordered.take(5), currentId = "p1", now = at, onOpen = { opened = it.id }, onNew = { fresh = true }, total = ordered.size, onAll = { all = true })) }
        rule.onNodeWithText("PROJECTS").assertIsDisplayed()
        rule.onNodeWithText("Needs you · waiting for your OK").assertIsDisplayed()
        rule.onNodeWithText("Ready to ship").assertIsDisplayed()
        rule.onNodeWithText("Working · 4 min").assertIsDisplayed()
        rule.onNodeWithText("Shipping · step 2 of 3").assertIsDisplayed()
        rule.onNodeWithText("Downloading · 45%").assertIsDisplayed()
        rule.onNodeWithText("All projects · 7").assertIsDisplayed()
        assertEquals("the idle ones are behind All projects", 0, rule.onAllNodes(androidx.compose.ui.test.hasText("Recipe box")).fetchSemanticsNodes().size)
        rule.onNodeWithText("Garden cam").performClick(); assertEquals("p2", opened)
        rule.onNodeWithText("All projects · 7").performClick(); assertEquals(true, all)
        rule.onNodeWithText("New project").performClick(); assertEquals(true, fresh)
        shoot("drawer")
    }

    @Test fun `side menu - search finds archived projects under their own heading`() {
        var opened: String? = null; var asked = 0
        val old = p(fake.project("p9", "Week planner (old)", archived = true))
        show { DrawerPanel(chats, null, 0, true, DrawerActions(), today = today, initialQuery = "week",
            projects = DrawerProjects(projects.take(5), now = at, onOpen = { opened = it.id }, all = projects, archived = listOf(old), onSearch = { asked++ })) }
        rule.waitForIdle()
        assertEquals("the archived projects are read when a search begins", 1, asked)
        rule.onNodeWithText("PROJECTS").assertIsDisplayed()
        rule.onNodeWithText("Week planner").assertIsDisplayed()   // sixth in the list: found though the menu shows five
        rule.onNodeWithText("ARCHIVED").assertIsDisplayed()
        rule.onNodeWithText("archived project").assertIsDisplayed()
        rule.onNodeWithText("Week planner (old)").performClick(); assertEquals("p9", opened)
        shoot("search-archived")
    }

    @Test fun `side menu - no projects yet says what a project is`() {
        show { DrawerPanel(chats, null, 0, true, DrawerActions(), today = today, projects = DrawerProjects(emptyList(), now = at)) }
        rule.onNodeWithText("A project is a folder of code with its own chats. Add a repo, or start from an idea.").assertIsDisplayed()
        rule.onNodeWithText("New project").assertIsDisplayed()
        shoot("drawer-none")
    }

    @Test fun `side menu - an old server shows no projects at all`() {
        show { DrawerPanel(chats, null, 0, true, DrawerActions(), today = today) }
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasText("PROJECTS")).fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasText("New project")).fetchSemanticsNodes().size)
    }

    @Test fun `side menu - small phone and large font`() {
        val ordered = ProjectLogic.order(projects)
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(3f, 1.6f)) {
                HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(320.dp, 700.dp).background(Hearth.colors.background)) { DrawerPanel(chats, "k1", 0, true, DrawerActions(), today = today, projects = DrawerProjects(ordered.take(5), now = at, total = 7)) } }
            }
        }
        rule.onNodeWithText("Needs you · waiting for your OK").assertIsDisplayed()
        shoot("drawer-small-large-font")
    }

    @Test fun `all projects page`() {
        show { AllProjectsPage(projects, at, today, {}, {}, {}, {}, {}) }
        rule.onNodeWithText("Recipe box").assertIsDisplayed()
        rule.onNodeWithText("Archived").assertIsDisplayed()
        shoot("projects-all")
    }

    private val pageChats = listOf(ChatSummary("c1", "One-page layout", lastAt = at - 60_000, projectId = "p1", running = true), ChatSummary("c0", "First look at the repo", lastAt = at - 2 * 24 * 3_600_000L, projectId = "p1"))

    @Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi")
    @Test fun `project page - ready to ship`() {
        var went = ""
        show(height = 980) { ProjectPage(ProjectPageUi(projects[0], pageChats, GitInfo(true, "main", false, "abc1234", emptyList()), agentsPreview = "# Soda tracker\nCounts cans. One page, no build step.\nHow to ship: tag and push.", now = at, today = today),
            ProjectPageActions(onAgents = { went = "agents" }, onChanges = { went = "changes" }, onChecks = { went = "checks" })) }
        rule.onNodeWithText("Soda tracker").assertIsDisplayed()
        rule.onNodeWithText("5 files changed").assertIsDisplayed()
        rule.onNodeWithText("64 lines").assertIsDisplayed()
        rule.onNodeWithText("One-page layout").assertIsDisplayed()
        rule.onNodeWithText("Read and edit").performClick(); assertEquals("agents", went)
        rule.onNodeWithText("5 files changed").performClick(); assertEquals("changes", went)
        // Like every settings row: values end at the right edge (16 inside the card), or just before the arrow.
        fun right(text: String) = rule.onNodeWithText(text, substring = true, useUnmergedTree = true).getUnclippedBoundsInRoot().right.value
        assertEquals(332f, right("Personal / soda-tracker"), 1f); assertEquals(332f, right("soda-tracker · private"), 1f); assertEquals(332f, right("1.3.2 ·"), 1f)
        assertEquals(310f, right("+212"), 1f)
        shoot("project-page")
    }

    @Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi")
    @Test fun `project page - checks unknown is never shown as passed`() {
        show(height = 980) { ProjectPage(ProjectPageUi(p(fake.project("p9", "Bird log", files = 2, checks = "something_new")), now = at, today = today), ProjectPageActions()) }
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasText("Passed", substring = true)).fetchSemanticsNodes().size)
    }

    @Test fun `project page - downloading`() {
        show { ProjectPage(ProjectPageUi(projects[3], now = at, today = today), ProjectPageActions()) }
        rule.onNodeWithText("Downloading weather-wall · 45%").assertIsDisplayed()
        assertEquals("no chat can start while it downloads", 0, rule.onAllNodes(androidx.compose.ui.test.hasText("New chat")).fetchSemanticsNodes().size)
        gone("Checks"); gone("Changes not read yet"); gone("No changes")
        shoot("project-downloading")
    }

    @Test fun `project page - download failed offers Try again and Remove`() {
        var did = ""
        val failed = p(fake.project("p8", "weather-wall", state = "needs_you", detail = "clone_failed", repo = "sam/weather-wall", cloneFailed = "The connection dropped part way. Nothing was downloaded."))
        show { ProjectPage(ProjectPageUi(failed, now = at, today = today), ProjectPageActions(onRetryClone = { did = "retry" }, onRemove = { did = "remove" })) }
        rule.onNodeWithText("The connection dropped part way. Nothing was downloaded.", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Try again").performClick(); assertEquals("retry", did)
        rule.onNodeWithText("Remove").performClick(); assertEquals("remove", did)
        // Nothing was downloaded: there is nothing to chat in, check or compare yet.
        gone("New chat"); gone("Checks"); gone("CHANGES"); gone("No changes"); gone("Changes not read yet")
        gone("Changes"); gone("Write one"); gone("No chats yet")
        shoot("project-download-failed")
    }

    @Test fun `project page - the repo was not made, with Try again`() {
        var again = 0
        val made = p(fake.project("p10", "Tide clock", lastChatId = "c10"))
        var ui by mutableStateOf(ProjectPageUi(made, now = at, today = today, repoProblem = "GitHub said the name tide-clock is taken."))
        show { ProjectPage(ui, ProjectPageActions(onRetryRepo = { again++ })) }
        rule.onNodeWithText("The project was made, the GitHub repo was not. GitHub said the name tide-clock is taken.").assertIsDisplayed()
        shoot("project-repo-failed")
        rule.onNodeWithText("Try again").performClick(); assertEquals(1, again)
        // While it is tried again the card says so and cannot be pressed twice.
        ui = ui.copy(repoBusy = true); rule.waitForIdle()
        rule.onNodeWithText("Trying again", substring = true).assertIsDisplayed(); gone("Try again")
        // Made: the card is gone.
        ui = ui.copy(project = p(fake.project("p10", "Tide clock", repo = "sam/tide-clock")), repoBusy = false); rule.waitForIdle()
        gone("Try again"); assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasText("the GitHub repo was not", substring = true)).fetchSemanticsNodes().size)
    }

    @Test fun `project page - archived, with Restore`() {
        var restored = false
        show { ProjectPage(ProjectPageUi(p(fake.project("p9", "Week planner (old)", archived = true)), now = at, today = today), ProjectPageActions(onRestore = { restored = true })) }
        rule.onNodeWithText("Restore").performClick(); assertEquals(true, restored)
        // Nothing runs in an archived project: no checks row and no new chat. What changed can still be read.
        gone("Checks"); gone("New chat"); rule.onNodeWithText("No changes").assertIsDisplayed()
        shoot("project-archived")
    }

    @Test fun `project page - could not load says why and offers Try again`() {
        var retried = false
        show { ProjectPage(ProjectPageUi(null, problem = "Can't reach the server. Check the connection and try again."), ProjectPageActions(onRetry = { retried = true })) }
        rule.onNodeWithText("Can't reach the server. Check the connection and try again.").assertIsDisplayed()
        rule.onNodeWithText("Try again").performClick(); assertEquals(true, retried)
    }

    @Test fun `archived projects`() {
        show { ArchivedProjectsPage(listOf(p(fake.project("p9", "Week planner (old)", archived = true)), p(fake.project("p10", "Sketches", archived = true))), null, {}, {}, {}) }
        rule.onNodeWithText("Week planner (old)").assertIsDisplayed()
        shoot("archived")
    }

    // ---- the editor

    private val text = "# Soda tracker\n\n## How to work here\n\nOne page, no build step. Keep it small.\n\n## Checks\n\n```sh\nnpm test\n```\n\n## How to ship\n\n```sh\ngit tag v\$VERSION\ngit push --tags\n```\n"
    private fun editor(s: DocState, starters: List<Pair<String, () -> Unit>> = emptyList(), onKeepMine: () -> Unit = {}, onUseTheirs: () -> Unit = {}, onSave: () -> Unit = {}) =
        show { DocEditorPage("AGENTS.md", "Soda tracker · Claude and the local models both follow it. Changes apply from the next message.", s, {}, onSave, {}, {}, onKeepMine, onUseTheirs, {}, starters = starters) }

    @Test fun `editor - edited, Save is on`() {
        var saved = false
        editor(DocState(loading = false, text = text + "\nNew line.", base = Doc(text, "v1")), onSave = { saved = true })
        rule.onNodeWithText("Save").performClick(); assertEquals(true, saved)
        shoot("agents-edited")
    }

    @Test fun `editor - changed somewhere else, the text stays and both can be compared`() {
        var kept = ""
        editor(DocState(loading = false, text = text + "\nMine.", base = Doc(text, "v1"), theirs = Doc(text + "\nTheirs.", "v2"), refused = true), onKeepMine = { kept = "mine" }, onUseTheirs = { kept = "saved" })
        rule.onNodeWithText("Not saved: this changed somewhere else. Your text is safe here. Nothing has been overwritten.").assertIsDisplayed()
        shoot("agents-conflict")
        rule.onNodeWithText("Compare").performClick()
        rule.onNodeWithText("Two versions").assertIsDisplayed()
        rule.onNodeWithText("The one you don\u2019t keep is set aside, not deleted.").assertIsDisplayed()
        rule.onNodeWithText("Keep mine").performClick(); assertEquals("mine", kept)
    }

    @Test fun `editor - save failed, the text is kept`() {
        editor(DocState(loading = false, text = text + "\nMine.", base = Doc(text, "v1"), problem = "Couldn't save: no connection. Your text is kept on this phone."))
        rule.onNodeWithText("Couldn't save: no connection. Your text is kept on this phone.").assertIsDisplayed()
        rule.onNodeWithText("Try again").assertIsDisplayed()
        shoot("agents-save-failed")
    }

    @Test fun `editor - unsaved text from last time`() {
        editor(DocState(loading = false, text = text + "\nHalf a thought", base = Doc(text, "v1"), restored = true))
        rule.onNodeWithText("Not saved yet. You typed this last time.").assertIsDisplayed()
        rule.onNodeWithText("Discard").performClick()
        rule.onNodeWithText("Discard what you typed?").assertIsDisplayed()
    }

    @Test fun `editor - no AGENTS_md yet offers a starter and a draft`() {
        var did = ""
        editor(DocState(loading = false, text = "", base = Doc("", "none", exists = false)), starters = listOf("Blank starter" to { did = "blank" }, "Draft one" to { did = "draft" }))
        rule.onNodeWithText("Draft one").performClick(); assertEquals("draft", did)
        shoot("agents-none")
    }

    @Test fun `editor - could not load`() {
        editor(DocState(loading = false, loadFailed = true, problem = "The server had a problem. Try again."))
        rule.onNodeWithText("The server had a problem. Try again.").assertIsDisplayed()
    }

    // ---- new project

    @Test fun `new project sheet`() {
        var did = ""
        show(height = 320) { NewProjectContent({ did = "repo" }, { did = "idea" }, { did = "archived" }) }
        rule.onNodeWithText("Add a repo").performClick(); assertEquals("repo", did)
        rule.onNodeWithText("Start from an idea").performClick(); assertEquals("idea", did)
        rule.onNodeWithText("Archived projects").performClick(); assertEquals("archived", did)
        shoot("new-project")
    }

    private val sources = listOf(RepoSource("github", "GitHub", "ok", "sam", null), RepoSource("forgejo", "Forgejo", "not_signed_in", null, "Not signed in for Personal"))
    private val repoList = listOf(
        RepoItem("github", "sam/weather-wall", "weather-wall", true, at - 3 * 24 * 3_600_000L, "main", null, null),
        RepoItem("github", "sam/tide-clock", "tide-clock", false, at - 20 * 24 * 3_600_000L, "main", null, null),
        RepoItem("github", "sam/soda-tracker", "soda-tracker", true, at - 3_600_000L, "main", null, "p1"),
    )

    @Test fun `add a repo - the list, with one already a project`() {
        var picked: String? = null; var opened: String? = null
        show(height = 620) { AddRepoContent(AddRepoUi(sources = sources, repos = repoList, searched = true, profileName = "Personal", today = today), AddRepoActions(onPick = { picked = it.name }, onOpenProject = { opened = it })) }
        rule.onNodeWithText("Already a project here · open it").assertIsDisplayed()
        rule.onNodeWithText("weather-wall").performClick(); assertEquals("weather-wall", picked)
        rule.onNodeWithText("soda-tracker").performClick(); assertEquals("p1", opened)
        shoot("add-repo-list")
    }

    @Test fun `add a repo - looking, nothing found, and a failed search`() {
        var ui by mutableStateOf(AddRepoUi(loading = true, profileName = "Personal"))
        var retried = false
        show(height = 620) { AddRepoContent(ui, AddRepoActions(onRetry = { retried = true })) }
        rule.onNodeWithText("Looking for repos").assertIsDisplayed()
        ui = AddRepoUi(query = "zzz", sources = sources, searched = true, profileName = "Personal"); rule.waitForIdle()
        rule.onNodeWithText("No repos match \u201czzz\u201d").assertIsDisplayed()
        ui = AddRepoUi(query = "zzz", problem = "GitHub didn't answer. Try again in a moment.", profileName = "Personal"); rule.waitForIdle()
        rule.onNodeWithText("GitHub didn't answer. Try again in a moment.").assertIsDisplayed()
        rule.onNodeWithText("Try again").performClick(); assertEquals(true, retried)
        shoot("add-repo-failed-search")
    }

    @Test fun `add a repo - picked, says exactly what will happen`() {
        var added = false
        show(height = 620) { AddRepoContent(AddRepoUi(sources = sources, repos = repoList, searched = true, picked = repoList[0], name = "weather-wall", profileName = "Personal", today = today), AddRepoActions(onAdd = { added = true })) }
        rule.onNodeWithText("Downloads its own copy into Personal / weather-wall").assertIsDisplayed()
        rule.onNodeWithText("The copy on GitHub is not touched until you ship").assertIsDisplayed()
        rule.onNodeWithText("Add project").performClick(); assertEquals(true, added)
        shoot("add-repo-picked")
    }

    @Test fun `add a repo - refused, the reason and the way on`() {
        var again = 0
        show(height = 620) { AddRepoContent(AddRepoUi(picked = repoList[0], name = "weather-wall", profileName = "Personal", today = today, addProblem = "GitHub won\u2019t open weather-wall for Personal\u2019s sign-in. Nothing was added. It may have been made private, or moved, since the list was loaded."), AddRepoActions(onAdd = { again++ })) }
        rule.onNodeWithText("Nothing was added", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Try again").performClick(); assertEquals(1, again)
        shoot("add-repo-refused")
    }

    private val draft = ProjectDraft("Recipe box", "recipe-box", "Personal / recipe-box", "# Recipe box\n\n## How to work here\n\nA single page of recipes with search.\n\n## Checks\n\n```sh\n```\n", "model", filesCount = 3, filesSkipped = listOf(".env"))

    @Test fun `make this a project - reading the chat`() {
        var cancelled = false
        show(height = 400) { MakeProjectContent(MakeProjectUi(), MakeProjectActions(onCancel = { cancelled = true })) }
        rule.onNodeWithText("Reading the chat").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick(); assertEquals(true, cancelled)
        shoot("make-loading")
    }

    @Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi")
    @Test fun `make this a project - the draft, the folder, the files and the repo switch`() {
        var repo: Boolean? = null; var created = false
        show(height = 960) { MakeProjectContent(MakeProjectUi(drafting = false, draft = draft, name = "Recipe box", agentsMd = draft.agentsMd, copyFiles = true), MakeProjectActions(onRepo = { repo = it }, onCreate = { created = true })) }
        rule.onNodeWithText("Personal / recipe-box").assertIsDisplayed()
        rule.onNodeWithText("Bring the 3 files this chat made").assertIsDisplayed()
        rule.onNodeWithText("Left out because they look like secrets: .env").assertIsDisplayed()
        rule.onNodeWithText("Off: the project stays on your server.").assertIsDisplayed()
        rule.onNodeWithText("Also create a GitHub repo").performClick(); assertEquals(true, repo)
        rule.onNodeWithText("Create project").performClick(); assertEquals(true, created)
        shoot("make-project")
    }

    @Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi")
    @Test fun `make this a project - refused keeps everything and says why`() {
        show(height = 960) { MakeProjectContent(MakeProjectUi(drafting = false, draft = draft.copy(drafted = "template", filesCount = 0), name = "Recipe box", agentsMd = draft.agentsMd, problem = "A project called Recipe box already exists here. Nothing was created."), MakeProjectActions()) }
        rule.onNodeWithText("A project called Recipe box already exists here. Nothing was created.").assertIsDisplayed()
        rule.onNodeWithText("No model was free to read the chat, so this AGENTS.md is a blank starter. You can fill it in now or later.").assertIsDisplayed()
        shoot("make-refused")
    }
}
