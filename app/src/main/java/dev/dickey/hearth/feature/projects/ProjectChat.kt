package dev.dickey.hearth.feature.projects

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.model.FileDiff
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectChanges
import dev.dickey.hearth.model.ProjectState
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

fun fileRoute(projectId: String, path: String) = "changes/$projectId/file?path=" + android.net.Uri.encode(path)

private fun openLink(ctx: android.content.Context, url: String, container: AppContainer) {
    try { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
    catch (_: Exception) { container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack("Nothing on this phone can open that link")) }
}

/** A clock that only ticks while something is counting. */
@Composable
private fun ticking(on: Boolean): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(on) { now = System.currentTimeMillis(); while (on) { delay(15_000); now = System.currentTimeMillis() } }
    return now
}

/** The Ship sheet of a project, wherever it was asked for. */
@Composable
fun ShipSheetHost(container: AppContainer, project: Project, go: (String) -> Unit) {
    val work = remember(project.id) { container.projectWork(project.id) }
    val ws by work.state.collectAsState()
    val sheet = ws.sheet ?: return
    HSheet(work::closeSheet) {
        ShipSheetContent(project.name, sheet, ShipSheetActions(
            onCancel = work::closeSheet, onShip = { container.scope.launch { work.ship() } }, onCommands = work::commands, onAskVersion = work::askVersion, onVersion = work::version,
            onPlan = { v -> container.scope.launch { work.plan(v) } }, onAgents = { work.closeSheet(); go("project/${project.id}/agents") },
        ))
    }
}

/** The card at the end of a project chat. [running]: a run is live in this chat; [offline]: what is shown is a saved copy. */
@Composable
fun ProjectChatCard(container: AppContainer, project: Project, running: Boolean, offline: Boolean, go: (String) -> Unit, send: (String) -> Unit) {
    val work = remember(project.id) { container.projectWork(project.id) }
    val ws by work.state.collectAsState()
    val ctx = LocalContext.current
    val now = ticking(project.ship?.running == true)
    var output by remember { mutableStateOf<String?>(null) }
    val ui = ChangesLogic.card(project, ws.changes, ws.checks, working = running || project.state == ProjectState.Working, saved = if (offline) (ws.changes?.at ?: project.changes?.at ?: project.updatedAt) else null,
        noPlan = ws.noPlanFor != null && ws.noPlanFor == project.agents.version)
    Column {
        ChangesCard(ui, CardActions(
            onDiff = { val only = ws.changes?.files?.singleOrNull(); go(if (only != null) fileRoute(project.id, only.path) else "changes/${project.id}") },
            onFile = { go(fileRoute(project.id, it.path)) },
            onCheck = { if (it == CheckAction.Run) container.scope.launch { work.runChecks() } else go("checks/${project.id}") },
            onFix = { send(ChangesLogic.fixMessage(ws.checks, project.checks.summary)) },
            onShip = { container.scope.launch { work.plan() } },
            onInstall = { openLink(ctx, it, container) }, onOutput = { output = it },
        ), now, ws.checksBusy)
        ws.notice?.let { Text(it, style = HearthType.caption, color = Hearth.colors.error, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)) }
    }
    output?.let { dev.dickey.hearth.feature.chat.CodeFullScreen("", it) { output = null } }
    ShipSheetHost(container, project, go)
}

/** "Shipping · 2 min · Stop" above the message box. */
@Composable
fun ProjectChatLine(container: AppContainer, project: Project) {
    val run = project.ship ?: return
    val work = remember(project.id) { container.projectWork(project.id) }
    val ws by work.state.collectAsState()
    ShipLine(run, ticking(run.running), ws.stopping) { container.scope.launch { work.stop() } }
}

@Composable
private fun offline(container: AppContainer): Boolean { val link by container.client.state.collectAsState(); return link != LinkState.Connected }

@Composable
fun ChangesRoute(container: AppContainer, id: String, onBack: () -> Unit, go: (String) -> Unit) {
    val work = remember(id) { container.projectWork(id) }
    val ws by work.state.collectAsState()
    val ps by container.projects.state.collectAsState()
    val p = ps.byId(id)
    // What is on screen is a snapshot: it changes only when the person says Reload.
    var shown by remember { mutableStateOf<ProjectChanges?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(ws.changes) { if (shown == null) shown = ws.changes }
    ChangesListScreen(
        ChangesListUi(p?.name ?: "Project", shown, loading = (ws.loading && shown == null) || busy, problem = ws.problem,
            moved = shown != null && ws.changes != null && ws.changes?.fingerprint != shown?.fingerprint, working = p?.state == ProjectState.Working, source = p?.repo?.source),
        onBack, onFile = { go(fileRoute(id, it.path)) },
        onReload = { scope.launch { busy = true; if (ws.changes?.fingerprint == shown?.fingerprint || ws.problem != null) work.load(); shown = work.state.value.changes ?: shown; busy = false } },
    )
}

@Composable
fun ChangeFileRoute(container: AppContainer, id: String, first: String, onBack: () -> Unit) {
    val work = remember(id) { container.projectWork(id) }
    val ws by work.state.collectAsState()
    val ps by container.projects.state.collectAsState()
    var path by rememberSaveable { mutableStateOf(first) }
    var tick by remember { mutableIntStateOf(0) }
    var diff by remember { mutableStateOf<FileDiff?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    // The list as it was when this file was read; the banner says when it has moved on.
    var list by remember { mutableStateOf<ProjectChanges?>(null) }
    LaunchedEffect(ws.changes) { if (list == null) list = ws.changes }
    LaunchedEffect(path, tick) {
        loading = true; problem = null
        if (tick > 0) { work.load(); list = work.state.value.changes ?: list }
        work.diff(path).fold({ if (it.path == path || it.path.isEmpty()) diff = it }, { e -> diff = diff?.takeIf { d -> d.path == path }; problem = (e as? ProjectsException)?.let { x -> if (x.offline) "No connection." else x.message } ?: "The server didn\u2019t answer." })
        loading = false
    }
    val files = list?.files?.let(ChangesLogic::order).orEmpty()
    val at = files.indexOfFirst { it.path == path }
    val gone = (list != null && at < 0) || (problem != null && diff == null && (ws.changes?.files?.none { it.path == path } == true))
    ChangeFileScreen(
        ChangeFileUi(files.getOrNull(at), diff?.takeIf { it.path == path || it.path.isEmpty() }, loading, problem,
            moved = list != null && ws.changes != null && ws.changes?.fingerprint != list?.fingerprint, working = ps.byId(id)?.state == ProjectState.Working,
            index = at.coerceAtLeast(0), count = files.size.coerceAtLeast(1), previous = files.getOrNull(at - 1)?.let { ChangesLogic.fileName(it.path) }, next = if (at >= 0) files.getOrNull(at + 1)?.let { ChangesLogic.fileName(it.path) } else null, gone = gone),
        onBack, onReload = { tick++ }, onStep = { d -> files.getOrNull(at + d)?.let { diff = null; path = it.path } },
    )
}

@Composable
fun ChecksRoute(container: AppContainer, id: String, onBack: () -> Unit, go: (String) -> Unit) {
    val work = remember(id) { container.projectWork(id) }
    val ws by work.state.collectAsState()
    val ps by container.projects.state.collectAsState()
    val ctx = LocalContext.current
    LaunchedEffect(id) { work.clearNotice() }
    ChecksScreen(ps.byId(id)?.name ?: "Project", ws.checks, ws.loading, ws.notice ?: ws.problem.takeIf { ws.checks == null }, ws.checksBusy, ws.acceptBusy, offline(container), ChecksActions(
        onBack = onBack, onRun = { container.scope.launch { work.runChecks() } }, onAccept = { k, c -> container.scope.launch { work.accept(k, c) } },
        onAgents = { go("project/$id/agents") }, onInstall = { openLink(ctx, it, container) }, onRetry = { container.scope.launch { work.load() } },
    ))
}
