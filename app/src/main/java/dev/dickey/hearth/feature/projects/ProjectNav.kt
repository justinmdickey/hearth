package dev.dickey.hearth.feature.projects

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.live.LookAtPage
import dev.dickey.hearth.feature.live.liveRoute
import dev.dickey.hearth.feature.live.rememberNow
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.feature.shell.Snack
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectTracker
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectTrackerState
import dev.dickey.hearth.feature.shell.ListNow
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.net.ProjectDetail
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.EditDialog
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.HeaderAction
import dev.dickey.hearth.ui.components.OpenRow
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import java.time.LocalDate
import kotlinx.coroutines.launch

/** What the person does to a project from anywhere: each says what happened in one line at the bottom. */
object ProjectDo {
    fun archive(c: AppContainer, p: Project, after: () -> Unit = {}) {
        c.scope.launch {
            val err = c.projects.setArchived(p.id, true)
            if (err != null) c.snacks.tryEmit(Snack(err))
            else { after(); c.snacks.tryEmit(Snack("${p.name} archived", undo = { restore(c, p, quiet = true) })) }
        }
    }
    fun restore(c: AppContainer, p: Project, quiet: Boolean = false) {
        c.scope.launch { val err = c.projects.setArchived(p.id, false); if (err != null) c.snacks.tryEmit(Snack(err)) else if (!quiet) c.snacks.tryEmit(Snack("${p.name} restored")) }
    }
    /** The chats go to Chats at once, the project to the archive. A refusal is the server's own sentence. */
    fun toChats(c: AppContainer, p: Project, after: () -> Unit = {}) {
        c.scope.launch {
            c.projects.toChats(p.id).onSuccess { chats ->
                chats.forEach { c.chatIndex.accept(it) }
                // A new chat that was about to start in it starts as a plain one.
                if (c.draftProjectNow() == p.id) c.sessions.blank()
                after(); c.snacks.tryEmit(Snack(ProjectLogic.toChatsDone(p, chats.size)))
            }.onFailure { c.snacks.tryEmit(Snack(it.message ?: "Couldn't turn it back into chats. Try again.")) }
        }
    }
    fun rename(c: AppContainer, p: Project, name: String) {
        val problem = ProjectLogic.nameProblem(name)
        if (problem != null) { c.snacks.tryEmit(Snack(problem)); return }
        if (name.trim() == p.name) return
        c.scope.launch { c.projects.rename(p.id, name)?.let { c.snacks.tryEmit(Snack(it)) } }
    }
    fun retryClone(c: AppContainer, p: Project) { c.scope.launch { c.projects.retryClone(p.id)?.let { c.snacks.tryEmit(Snack(it)) } } }
    fun remove(c: AppContainer, p: Project, after: () -> Unit = {}) {
        c.scope.launch { val err = c.projects.remove(p.id); if (err != null) c.snacks.tryEmit(Snack(err)) else { after(); c.snacks.tryEmit(Snack("${p.name} removed")) } }
    }
}

/** The long-press sheet of a project, and its rename dialog. [project] null = nothing shown. */
@Composable
fun ProjectOptions(container: AppContainer, project: Project?, onPage: ((Project) -> Unit)?, onDismiss: () -> Unit, afterArchive: () -> Unit = {}, afterToChats: () -> Unit = {}) {
    var renaming by remember { mutableStateOf<Project?>(null) }
    var plain by remember { mutableStateOf<Project?>(null) }
    val features = container.projects.state.collectAsState().value.features
    if (project != null && renaming == null && plain == null) ProjectOptionsSheet(
        project, onPage = onPage?.let { f -> { onDismiss(); f(project) } },
        onRename = { renaming = project },
        onArchive = { onDismiss(); ProjectDo.archive(container, project, afterArchive) },
        onRestore = { onDismiss(); ProjectDo.restore(container, project) },
        onDismiss = onDismiss, onToChats = if (ProjectLogic.canToChats(project, features)) ({ plain = project }) else null,
    )
    plain?.let { p -> ToChatsDialog(p, onConfirm = { ProjectDo.toChats(container, p, afterToChats) }, onDismiss = { plain = null; onDismiss() }) }
    renaming?.let { p -> EditDialog("Rename project", p.name, onSave = { t -> renaming = null; onDismiss(); ProjectDo.rename(container, p, t) }, onDismiss = { renaming = null; onDismiss() }, placeholder = "Project name") }
}

/** Reads the cards of [project]'s page now, after each connection, and again when [turn] is another; the server says the rest by itself. Without the feature nothing is asked. */
@Composable
fun KnowPage(container: AppContainer, project: String?, turn: Any? = null) {
    val on = container.projects.state.collectAsState().value.features.projectCards
    LaunchedEffect(project, on, turn) {
        if (project == null || !on) return@LaunchedEffect
        launch { container.client.connected.collect { container.pages.load(project) } }
        container.pages.load(project)
    }
}

/** The project page, kept fresh by the list's pushes and its own read. */
@Composable
fun ProjectRoute(container: AppContainer, id: String, onBack: () -> Unit, openChat: (String) -> Unit, newChat: (Project) -> Unit, go: (String) -> Unit) {
    val st by container.projects.state.collectAsState()
    val chats by container.chatIndex.chats.collectAsState()
    val link by container.client.state.collectAsState()
    var detail by remember(id) { mutableStateOf<ProjectDetail?>(null) }
    var problem by remember(id) { mutableStateOf<String?>(null) }
    var loading by remember(id) { mutableStateOf(true) }
    var preview by remember(id) { mutableStateOf<String?>(null) }
    var tracker by remember(id) { mutableStateOf<ProjectTracker?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var options by remember { mutableStateOf(false) }
    val now = rememberNow()
    val p = st.byId(id) ?: detail?.project
    val pages by container.pages.state.collectAsState()
    val lives by container.lives.state.collectAsState()
    val cards = pages[id]?.cards?.takeIf { st.features.projectCards }
    // Archived, its cards come to rest; restored, they are read again.
    KnowPage(container, id, p?.archived)
    LookAtPage(container, id.takeIf { st.features.widgets && link == LinkState.Connected && p?.archived == false && cards.orEmpty().any { it.live != null } })
    val work = remember(id) { container.projectWork(id) }
    // Read again when the project changed (a push), when the connection came back, and on Try again.
    LaunchedEffect(id, tick, link == LinkState.Connected, p?.updatedAt) {
        loading = true
        // The changed files and the checks too: Ship and Fix the checks rest on them. Not cut short when this page is left.
        container.scope.launch { work.load() }
        try { val d = container.projectsApi.get(id); detail = d; problem = null; container.projects.apply(d.project) }
        catch (e: ProjectsException) { problem = if (e.offline && (detail != null || p != null)) "Offline. Showing the last saved copy." else e.message }
        loading = false
    }
    LaunchedEffect(id, tick, link == LinkState.Connected, st.features.projectTracker) {
        if (st.features.projectTracker) try { tracker = container.projectsApi.tracker(id) } catch (_: ProjectsException) { tracker = null }
    }
    LaunchedEffect(id, p?.agents?.version, p?.agents?.exists) {
        if (p?.agents?.exists == true) try { preview = container.projectsApi.agents(id).text.lineSequence().filter { it.isNotBlank() }.take(4).joinToString("\n") } catch (_: ProjectsException) {} else preview = null
    }
    val ws by work.state.collectAsState()
    // How a ship ended is on this page: the chat need not say it any more.
    LaunchedEffect(p?.ship?.id, p?.ship?.running) { p?.ship?.takeIf { !it.running }?.let { work.shipSeen(it.id) } }
    val current by container.sessions.current.collectAsState()
    val pageChats = ProjectLogic.pageChats(detail?.chats, chats, id)
    val fixIn = p?.let { ChangesLogic.fixChat(pageChats, it, current) }
    // The page is still there for a moment while the chat slides in: one message a visit.
    var fixSent by remember(id) { mutableStateOf(false) }
    var output by remember { mutableStateOf<String?>(null) }
    val repoProblems by container.projects.repoProblems.collectAsState()
    var repoBusy by remember(id) { mutableStateOf(false) }
    ProjectPage(
        ProjectPageUi(p, pageChats, detail?.git, loading, problem, preview, now, LocalDate.now(),
            offer = p?.let { ChangesLogic.offer(it, ws.changes, ws.checks, noPlan = ws.noPlanFor != null && ws.noPlanFor == it.agents.version) } ?: ShipOffer(), offline = link != LinkState.Connected, fixIn = fixIn?.title, stopping = ws.stopping, shipNotice = ws.notice,
            repoProblem = repoProblems[id], repoBusy = repoBusy,
            autoShip = p?.takeIf { ProjectLogic.showsAutoShip(it, st.features) }?.let { AutoShipUi(ws.autoBusy, ws.autoNotice) },
            cards = cards, reading = lives.reading, tracker = tracker),
        ProjectPageActions(
            onBack = onBack, onRetry = { tick++ }, onAgents = { go("project/$id/agents") }, onOpenChat = openChat, onNewChat = { p?.let(newChat) },
            onChanges = { go("changes/$id") }, onChecks = { go("checks/$id") }, onMore = { options = true },
            onRestore = { p?.let { ProjectDo.restore(container, it) } }, onArchive = { p?.let { ProjectDo.archive(container, it, onBack) } },
            onShip = { container.scope.launch { work.plan() } }, onOutput = { output = it }, onStop = { container.scope.launch { work.stop() } },
            onFix = { fixIn?.takeIf { !fixSent }?.let { fixSent = true; container.chatAsk.value = ChatAsk(it.id, ChangesLogic.fixMessage(ws.checks, p?.checks?.summary), System.currentTimeMillis()); openChat(it.id) } },
            onAutoShip = { on, files -> if (on) files?.let(work::askAutoShip) else container.scope.launch { work.autoShip(false) } },
            onResume = { files -> container.scope.launch { work.autoShip(true, files.version) } },
            onRetryRepo = { if (!repoBusy) { repoBusy = true; container.scope.launch { container.projects.retryRepo(id); repoBusy = false } } },
            onRetryClone = { p?.let { ProjectDo.retryClone(container, it) } }, onRemove = { p?.let { ProjectDo.remove(container, it, onBack) } },
            onRefreshCard = p?.profile?.takeIf { st.features.widgets }?.let { profile -> { card -> container.scope.launch { container.lives.refresh(profile, card, id)?.let { container.snacks.tryEmit(Snack(it)) } } } },
            onLiveCards = { p?.profile?.let { go(liveRoute(it)) } },
        ),
    )
    output?.let { dev.dickey.hearth.feature.chat.CodeFullScreen("", it) { output = null } }
    p?.let { ShipSheetHost(container, it, go) }
    ws.autoAsk?.let { ask -> AutoShipDialog(ask, onYes = { seen -> container.scope.launch { work.autoShip(true, seen) } }, onDismiss = work::closeAutoShip) }
    ProjectOptions(container, p.takeIf { options }, onPage = null, onDismiss = { options = false }, afterArchive = onBack, afterToChats = onBack)
}

/** AGENTS.md of a project, as a full page. */
@Composable
fun AgentsRoute(container: AppContainer, id: String, onBack: () -> Unit) {
    val editor = remember(id) { container.agentsEditor(id) }
    val s by editor.state.collectAsState()
    val st by container.projects.state.collectAsState()
    val scope = rememberCoroutineScope()
    val p = st.byId(id)
    var drafting by remember { mutableStateOf(false) }
    var lead by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(id) { editor.open() }
    // Someone else (a chat, another phone) saved it while it is open here.
    LaunchedEffect(p?.agents?.version) { editor.changedElsewhere(p?.agents?.version) }
    DocEditorPage(
        "AGENTS.md", (p?.name?.let { "$it · " } ?: "") + "Claude and the local models both follow it. Changes apply from the next message.", s,
        onEdit = { lead = null; editor.edit(it) }, onSave = { scope.launch { if (editor.save()) container.projects.reread(id) } }, onBack = onBack, onRetry = { scope.launch { editor.open() } },
        onKeepMine = { scope.launch { if (editor.keepMine()) container.projects.reread(id) } }, onUseTheirs = { editor.useTheirs() }, onDiscard = { editor.discard() },
        placeholder = "What this project is, how to work here, how to check it, how to ship it.",
        asideText = { editor.aside()?.text }, onDeleteAside = { editor.deleteAside() },
        starters = if (s.isNew) listOf(
            "Blank starter" to { editor.edit(ProjectLogic.starterAgents(p?.name ?: "Project")); lead = "A blank starter. Fill in what matters: nothing is saved until you tap Save." },
            "Draft one" to {
                scope.launch {
                    drafting = true
                    try {
                        val d = container.projectsApi.agentsDraft(id)
                        if (editor.state.value.text.isEmpty()) { editor.edit(d.agentsMd); lead = if (d.drafted == "model") "A first draft, written from what is in the repo. Check it: nothing is saved until you tap Save." else "A blank starter. Fill in what matters: nothing is saved until you tap Save." }
                    } catch (e: ProjectsException) {
                        if (editor.state.value.text.isEmpty()) { editor.edit(ProjectLogic.starterAgents(p?.name ?: "Project")); lead = "Couldn\u2019t write a draft, so this is a blank starter. Nothing is saved until you tap Save." }
                    }
                    drafting = false
                }
            },
        ) else emptyList(),
        starterBusy = drafting, lead = lead,
    )
}

/** A profile's instructions, as a full page with the same never-lose-text rules. */
@Composable
fun InstructionsRoute(container: AppContainer, profile: String, onBack: () -> Unit) {
    val editor = remember(profile) { container.instructionsEditor(profile) }
    val s by editor.state.collectAsState()
    val scope = rememberCoroutineScope()
    val name = container.profiles.state.collectAsState().value.profiles.firstOrNull { it.id == profile }?.name
    LaunchedEffect(profile) { editor.open() }
    DocEditorPage(
        "Instructions", (name?.let { "$it · " } ?: "") + "Read at the start of every chat in this profile.", s,
        onEdit = { editor.edit(it) }, onSave = { scope.launch { editor.save() } }, onBack = onBack, onRetry = { scope.launch { editor.open() } },
        onKeepMine = { scope.launch { editor.keepMine() } }, onUseTheirs = { editor.useTheirs() }, onDiscard = { editor.discard() },
        placeholder = "How the assistant should behave in this profile.", mono = false,
        asideText = { editor.aside()?.text }, onDeleteAside = { editor.deleteAside() },
    )
}

@Composable
fun ArchivedRoute(container: AppContainer, onBack: () -> Unit, go: (String) -> Unit) {
    val st by container.projects.state.collectAsState()
    var problem by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(st.profile, tick) { problem = null; problem = container.projects.loadArchived() }
    ArchivedProjectsPage(st.archived, problem, onBack, onRestore = { ProjectDo.restore(container, it) }, onOpen = { go("project/${it.id}") }, onRetry = { tick++ })
}

/** Every project of the profile, most urgent first. */
@Composable
fun AllProjectsPage(projects: List<Project>, now: Long, today: LocalDate, onBack: () -> Unit, onOpen: (Project) -> Unit, onLong: (Project) -> Unit, onNew: () -> Unit, onArchived: () -> Unit, listed: ListNow = ListNow.Ready, onRetry: () -> Unit = {}) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader("Projects", onBack = onBack, actions = listOf(HeaderAction(HIcons.Plus, "New project", onClick = onNew)))
        dev.dickey.hearth.ui.components.LoadLine(projects.isEmpty() && listed == ListNow.Loading)
        if (projects.isEmpty() && listed == ListNow.Failed) { dev.dickey.hearth.ui.components.StateBlock("Couldn\u2019t load the projects", action = "Try again", onAction = onRetry); return@Column }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            if (projects.isNotEmpty()) SettingsSection(null) { ProjectLogic.order(projects).forEach { p -> ProjectGroupRow(p, now, today, { onOpen(p) }, { onLong(p) }) } }
            else if (listed == ListNow.Ready) Column(Modifier.fillMaxWidth().padding(top = 48.dp, bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("No projects yet", style = HearthType.title, color = c.textSecondary)
                Spacer(Modifier.height(8.dp))
                PillButton("New project", onNew, quiet = true)
            }
            SettingsSection(null) { OpenRow("Archived", onClick = onArchived) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
fun AllProjectsRoute(container: AppContainer, onBack: () -> Unit, onOpen: (Project) -> Unit, onNew: () -> Unit, go: (String) -> Unit) {
    val st by container.projects.state.collectAsState()
    val link by container.client.state.collectAsState()
    var long by remember { mutableStateOf<Project?>(null) }
    AllProjectsPage(st.projects, System.currentTimeMillis(), LocalDate.now(), onBack, onOpen, { long = it }, onNew, { go("projects/archived") }, listed = ListNow.of(st.loaded, st.problem, link), onRetry = container::retryLists)
    ProjectOptions(container, long?.let { st.byId(it.id) }, onPage = { go("project/${it.id}") }, onDismiss = { long = null })
}

/** The "New project" sheet and the "Add a repo" sheet after it. [step]: "menu" or "repo". */
@Composable
fun NewProjectSheets(container: AppContainer, step: String, onStep: (String?) -> Unit, onIdea: () -> Unit, onArchived: () -> Unit, onAdded: (Project) -> Unit, onOpenProject: (Project) -> Unit) {
    val profiles by container.profiles.state.collectAsState()
    val scope = rememberCoroutineScope()
    val profile = profiles.current
    if (step == "menu" || profile == null) { HSheet({ onStep(null) }) { NewProjectContent(onRepo = { onStep("repo") }, onIdea = { onStep(null); onIdea() }, onArchived = { onStep(null); onArchived() }) }; return }
    val ctl = remember(profile.id) { container.addRepo?.takeIf { it.profile == profile.id } ?: AddRepoController(container.projectsApi, container.projects, profile.id, profile.name, container.scope).also { container.addRepo = it; it.start() } }
    val ui by ctl.state.collectAsState()
    val close = { container.addRepo = null; onStep(null) }
    HSheet(close) {
        AddRepoContent(ui, AddRepoActions(
            onQuery = ctl::query, onRetry = ctl::retry, onPick = ctl::pick, onUnpick = ctl::unpick, onName = ctl::name, onCancel = close,
            onAdd = { scope.launch { ctl.add()?.let { p -> close(); onAdded(p) } } },
            onOpenProject = { pid -> container.projects.state.value.byId(pid)?.let { p -> close(); onOpenProject(p) } },
        ))
    }
}

/** "Make this a project" over a chat. */
@Composable
fun MakeProjectSheet(container: AppContainer, chat: ChatSummary, onDismiss: () -> Unit, onMade: (Project) -> Unit) {
    val scope = rememberCoroutineScope()
    val ctl = remember(chat.id) { container.makeProject?.takeIf { it.chatId == chat.id } ?: MakeProjectController(container.projectsApi, container.projects, chat.id, chat.title).also { container.makeProject = it } }
    val ui by ctl.state.collectAsState()
    LaunchedEffect(ctl) { if (ui.draft == null && ui.draftProblem == null) ctl.draft() }
    val close = { container.makeProject = null; onDismiss() }
    HSheet(close) {
        MakeProjectContent(ui, MakeProjectActions(
            onName = ctl::name, onRepo = ctl::repo, onFiles = ctl::files, onCancel = close, onRetryDraft = { scope.launch { ctl.draft() } },
            onCreate = {
                container.scope.launch {
                    val made = ctl.create() ?: return@launch
                    made.chat?.let { container.chatIndex.accept(it) }
                    close(); onMade(made.project)
                    made.repoError?.let { container.projects.repoFailed(made.project.id, it) }
                    val note = made.repoError?.let { ProjectLogic.repoNotMade(it) + " Open the project to try again." } ?: made.filesError?.let { "The project was made, the files were not copied. $it" }
                    container.snacks.tryEmit(Snack(note ?: "This chat is now the project ${made.project.name}"))
                }
            },
        ))
    }
}

/** A project that was just added opens on a new chat in it; one that is still downloading, failed or already has chats opens on its page. */
fun startsInChat(p: Project): Boolean = ProjectLogic.canNewChat(p) && p.stateDetail != "clone_failed" && p.lastChatId == null

/**
 * A chat that was opened from a project's page: Back leads there again. [chat] null = the new chat that was started there, whatever its id becomes;
 * [blanks] tells it from a later new chat. [trail] = the pages that lay over the chat screen, the project's page last. [under] = what lay under them.
 */
data class ProjectReturn(val project: String, val chat: String?, val trail: List<String>, val under: Under, val blanks: Int = 0) {
    /** The chat screen as it was when the page was opened: the chat ([id] null = the empty new one, in [draft]) and where its own Back leads. */
    data class Under(val id: String?, val draft: String?, val inbox: String?)

    /** Whether the chat on the screen ([current] null = the empty new one, in [draft]) is still that chat. [known] = its row in the list, if it has one yet. */
    fun holds(current: String?, draft: String?, blanks: Int, known: ChatSummary?): Boolean = when {
        chat != null -> current == chat
        blanks != this.blanks -> false
        current == null -> draft == project
        else -> known == null || known.projectId == project
    }
}
