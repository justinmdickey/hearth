package dev.dickey.hearth.feature.profiles

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.ConnectorsState
import dev.dickey.hearth.feature.projects.Notice
import dev.dickey.hearth.feature.projects.Tone
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.feature.shell.Snack
import dev.dickey.hearth.model.AccountConnector
import dev.dickey.hearth.model.ConnectorState
import dev.dickey.hearth.model.ConnectorTool
import dev.dickey.hearth.ui.components.ActionRow
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.ChoiceRow
import dev.dickey.hearth.ui.components.Dot
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.GroupPick
import dev.dickey.hearth.ui.components.GroupRow
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.InfoRow
import dev.dickey.hearth.ui.components.PickerDialog
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.components.ToggleRow
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class ConnectorListActions(val onOpen: (AccountConnector) -> Unit = {}, val onSwitch: (AccountConnector, Boolean) -> Unit = { _, _ -> }, val onFix: (ConnectorFix) -> Unit = {}, val onRefresh: () -> Unit = {}, val onNew: (Boolean) -> Unit = {}, val onUse: (Boolean) -> Unit = {})

/** What is wrong or old, over the list or the connector. Offline says so once, not twice. */
@Composable
private fun Notes(st: ConnectorsState, more: String? = null) {
    val pad = Modifier.padding(horizontal = 12.dp).padding(top = 12.dp)
    if (st.offline) Notice(ConnectorLogic.OFFLINE, pad, Tone.Quiet)
    else st.problem?.let { Notice(it, pad) }
    more?.let { Notice(it, pad, Tone.Quiet) }
}

/** The connectors of the Claude account in one profile: a row each, with its state and its switch. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectorsContent(st: ConnectorsState, profile: String, a: ConnectorListActions, order: List<String> = emptyList(), pulled: Boolean = false, who: ProfileUi? = null) {
    val list = st.list
    var choosing by remember { mutableStateOf(false) }
    var open by rememberSaveable { mutableStateOf(false) }
    if (choosing && who != null) ProfileChoice(who) { choosing = false }
    PullToRefreshBox(isRefreshing = pulled, onRefresh = a.onRefresh, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            val new = st.newOn?.takeIf { list?.available == true }
            if (who != null || list?.available == true) SettingsSection(null) {
                who?.let { ProfileRow(it) { choosing = true } }
                if (list?.available == true) ToggleRow("Use connectors in $profile", st.used, a.onUse, enabled = st.live)
                new?.let { ToggleRow("New connectors", it, a.onNew, enabled = st.live, second = ConnectorLogic.NEW_SAYS, secondLines = 5) }
            }
            when {
                list == null && st.loading -> Row(Modifier.fillMaxWidth().padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), color = Hearth.colors.accentText, trackColor = Hearth.colors.track, strokeWidth = 2.dp)
                    Text("Asking Claude…", style = HearthType.body, color = Hearth.colors.textSecondary, modifier = Modifier.padding(start = 12.dp))
                }
                list == null -> Empty(st.problem ?: "Nothing loaded yet", ConnectorFix.Retry, true, a.onFix)
                list.connectors.isEmpty() -> { Notes(st); ConnectorLogic.empty(list).let { (line, fix) -> Empty(line, fix, !st.loading && (st.live || fix != ConnectorFix.TurnOn), a.onFix) } }
                else -> {
                    Notes(st, list.message)
                    val (waits, rest) = ConnectorLogic.placed(list.connectors, order).partition(ConnectorLogic::waits)
                    @Composable fun rows(l: List<AccountConnector>) = l.forEach { c -> androidx.compose.runtime.key(ConnectorLogic.key(c)) { ProviderSwitchRow(ConnectorLogic.row(c, st.isOn(c), profile, st.live), { a.onOpen(c) }, lines = 4, secondLines = 4) { v -> a.onSwitch(c, v) } } }
                    if (rest.isNotEmpty()) SettingsSection(null) { rows(rest) }
                    if (waits.isNotEmpty()) SettingsSection(null) { FoldRow(ConnectorLogic.waiting(waits.size), open) { open = !open }; if (open) rows(waits) }
                    Text("Add and remove connectors on claude.ai.", style = HearthType.caption, color = Hearth.colors.textMuted, modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp))
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** Whose switches these are. Tap to see another profile's. */
@Composable
private fun ProfileRow(who: ProfileUi, onClick: () -> Unit) = GroupRow(
    who.active.name, Modifier.semantics { contentDescription = "Profile: ${who.active.name}" }, onClick = onClick, onClickLabel = "Choose another profile", chevron = false, titleLines = 1, titleStyle = HearthType.title,
    leading = { Box(Modifier.clearAndSetSemantics { }) { ProfileAvatar(who.active.name, who.active.accent, 28, who.active.icon) } }, trailing = { HIcon(HIcons.ChevronDown, null, Hearth.colors.textMuted, size = 20.dp) },
)

@Composable
private fun FoldRow(text: String, open: Boolean, onClick: () -> Unit) = GroupRow(
    text, Modifier.semantics { stateDescription = if (open) "Open" else "Closed" }, onClick = onClick, chevron = !open,
    trailing = if (open) ({ HIcon(HIcons.ChevronDown, null, Hearth.colors.textMuted, size = 20.dp) }) else null,
)

@Composable
private fun ProfileChoice(who: ProfileUi, onDismiss: () -> Unit) = HSheet(onDismiss) { ProfileChoiceContent(who, onDismiss) }

/** The profiles, to look at the connectors of. It does not change the profile you chat in. */
@Composable
fun ProfileChoiceContent(who: ProfileUi, onDismiss: () -> Unit) = Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = GROUP_SIDE).padding(bottom = 24.dp)) {
    Group {
        who.items.forEach { p ->
            val on = p.id == who.active.id
            GroupPick(p.name, on, { onDismiss(); if (!on) who.onSwitch(p.id) }, leading = { Box(Modifier.clearAndSetSemantics { }) { ProfileAvatar(p.name, p.accent, 28, p.icon) } })
        }
    }
}

@Composable
private fun Empty(line: String, fix: ConnectorFix, enabled: Boolean, onFix: (ConnectorFix) -> Unit) = Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    Text(line, style = HearthType.title, color = Hearth.colors.textSecondary, textAlign = TextAlign.Center)
    Spacer(Modifier.height(8.dp))
    if (fix == ConnectorFix.Retry) TextAction(fix.label, { onFix(fix) }, enabled = enabled) else PillButton(fix.label, { onFix(fix) }, enabled = enabled, quiet = true)
}

class ConnectorActions(val onSwitch: (Boolean) -> Unit = {}, val onSignIn: () -> Unit = {}, val onCheck: () -> Unit = {}, /** The tool runs without a question from now on, or asks again. */ val onAlways: (ConnectorTool, Boolean) -> Unit = { _, _ -> },
    /** Back to the profile's default. Null = this server can't. */ val onFollow: (() -> Unit)? = null)

/** One connector: its switch, how it is, and what its tools may do. [said] = what the last check came to. */
@Composable
fun ConnectorContent(c: AccountConnector, st: ConnectorsState, profile: String, said: String?, a: ConnectorActions) {
    val col = Hearth.colors
    val on = st.isOn(c)
    val busy = c.id in st.busy
    var picking by rememberSaveable(c.id) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Notes(st)
        if (said != null && st.problem == null) Notice(said, Modifier.padding(horizontal = 12.dp).padding(top = 12.dp), if (c.state == ConnectorState.Ready) Tone.Good else Tone.Quiet)
        SettingsSection(null) {
            ToggleRow("Use in $profile", on, a.onSwitch, enabled = st.live && ConnectorLogic.maySwitch(c, on), second = ConnectorLogic.whose(c))
            if (on || ConnectorLogic.blocked(c)) {
                val (line, tone) = ConnectorLogic.state(c, on)
                GroupRow(line, second = ConnectorLogic.why(c), secondLines = 8, leading = if (tone != Tone.Quiet) ({ Dot(col.warning) }) else null)
                if (busy) InfoRow("One moment…", "")
                else if (st.live && !ConnectorLogic.blocked(c)) {
                    if (c.canSignIn) ActionRow("Sign in on claude.ai", a.onSignIn)
                    if (c.state != ConnectorState.Ready) ActionRow("Check again", a.onCheck)
                }
            }
            if (a.onFollow != null && c.followsDefault == false && st.live && c.id !in st.moving) ActionRow(ConnectorLogic.FOLLOW, a.onFollow, second = st.newOn?.let(ConnectorLogic::defaultIs))
        }
        // Nothing its tools may do counts while it is blocked.
        val tools = if (ConnectorLogic.blocked(c)) emptyList() else c.tools
        if (tools == null) { if (st.loading) Text("Loading…", style = HearthType.body, color = col.textSecondary, modifier = Modifier.padding(horizontal = 28.dp, vertical = 16.dp)) }
        else {
            val g = ConnectorLogic.groups(tools)
            if (g.asks.isNotEmpty()) {
                SettingsSection("Permissions") { g.asks.forEach { t ->
                    val line = ConnectorLogic.toolLine(t, tools); val now = if (t.always) ConnectorLogic.ALWAYS else ConnectorLogic.ASK
                    if (!ConnectorLogic.chooses(t)) ToolRow(t, tools) else if (st.live && !busy) ChoiceRow(line, now) { picking = t.name } else ToolRow(t, tools, now)
                } }
                Text(ConnectorLogic.only(profile), style = HearthType.caption, color = col.textMuted, modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp))
                g.asks.firstOrNull { it.name == picking && ConnectorLogic.chooses(it) }?.let { t ->
                    PickerDialog(ConnectorLogic.toolLine(t, tools), listOf(false to ConnectorLogic.ASK, true to ConnectorLogic.ALWAYS), t.always, { v -> if (v != t.always) a.onAlways(t, v) }, { picking = null })
                }
            }
            if (g.runs.isNotEmpty()) SettingsSection("Runs by itself") { g.runs.forEach { t -> ToolRow(t, tools) } }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ToolRow(t: ConnectorTool, all: List<ConnectorTool>, value: String? = null) =
    GroupRow(ConnectorLogic.toolLine(t, all), second = if (t.destructive) ConnectorLogic.ALWAYS_ASKS else null, value = value, valueColor = Hearth.colors.textMuted, titleLines = 3, secondLines = 2)

// ---- the routes

/** The page of a profile's connectors, or of one of them. */
fun connectorsRoute(profile: String, connector: String? = null) = "profile/" + Uri.encode(profile) + "/connectors" + (connector?.let { "/" + Uri.encode(it) } ?: "")

private fun AppContainer.switchConnector(profile: String, c: AccountConnector, on: Boolean) {
    scope.launch { if (connectors.set(profile, c.id, on) == true) snacks.tryEmit(Snack(ConnectorLogic.NEXT_MESSAGE)) }
}
private fun AppContainer.followDefault(profile: String, id: String) {
    scope.launch { if (connectors.follow(profile, id) == true) snacks.tryEmit(Snack(ConnectorLogic.NEXT_MESSAGE)) }
}

@Composable
fun ConnectorsScreen(container: AppContainer, profile: String, onBack: () -> Unit, onClaude: (profile: String) -> Unit = {}, onOpen: (profile: String, connector: String) -> Unit) {
    // Another profile's switches are looked at here, on the same page: Back leaves it.
    var at by rememberSaveable { mutableStateOf(profile) }
    androidx.compose.runtime.key(at) { ConnectorsOf(container, at, { at = it }, onBack, { onClaude(at) }, { onOpen(at, it) }) }
}

@Composable
private fun ConnectorsOf(container: AppContainer, id: String, onProfile: (String) -> Unit, onBack: () -> Unit, onClaude: () -> Unit, onOpen: (String) -> Unit) {
    val all by container.connectors.state.collectAsState()
    val profiles by container.profiles.state.collectAsState()
    val st = all[id] ?: ConnectorsState(loading = true)
    val scope = rememberCoroutineScope()
    // The order is taken from the first list the server gives and kept until the page is pulled down.
    var order by remember { mutableStateOf<List<String>?>(null) }
    var pulled by remember { mutableStateOf(false) }
    val rows = st.list?.connectors.orEmpty()
    LaunchedEffect(st.live, rows.isEmpty(), order == null) { if (order == null && st.live && rows.isNotEmpty()) order = rows.map(ConnectorLogic::key) }
    fun again() { scope.launch { pulled = true; try { container.connectors.load(id, refresh = true); order = null } finally { pulled = false } } }
    LaunchedEffect(id) {
        container.connectors.load(id)
        fun now() = container.connectors.state.value[id]?.takeIf { it.live }?.list
        if (now()?.let { ConnectorLogic.old(it, System.currentTimeMillis()) } == true) container.connectors.load(id, refresh = true)
        // Something is still on its way on the server: look again a few times, then leave it.
        repeat(5) { if (now()?.let { l -> l.checking || l.connectors.any { it.on && it.state == ConnectorState.Connecting } } != true) return@LaunchedEffect; delay(4000); container.connectors.load(id) }
    }
    LaunchedEffect(id) { container.client.connected.collect { container.connectors.load(id) } }
    val accents by container.profiles.accents.collectAsState()
    val appWide = container.settings.appearance.collectAsState(dev.dickey.hearth.data.Appearance()).value.accent
    val items = profiles.profiles.filter { !it.archived }.map { p -> ProfileItem(p.id, p.name, androidx.compose.ui.graphics.Color((accents[p.id] ?: dev.dickey.hearth.data.ProfileAccents.defaultFor(p, appWide)).value), p.topicCount, p.icon) }
    val who = items.firstOrNull { it.id == id }?.let { ProfileUi(it, items, onSwitch = onProfile) }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Connectors", onBack = onBack)
        ConnectorsContent(st, profiles.profiles.firstOrNull { it.id == id }?.name ?: "this profile", ConnectorListActions(
            onOpen = { onOpen(it.id) }, onSwitch = { c, v -> container.switchConnector(id, c, v) }, onRefresh = ::again, onNew = { v -> container.scope.launch { if (container.connectors.setNew(id, v)) container.snacks.tryEmit(Snack(ConnectorLogic.NEXT_MESSAGE)) } },
            onUse = { v -> container.scope.launch { container.connectors.use(id, v) } },
            onFix = { f -> when (f) { ConnectorFix.TurnOn -> container.scope.launch { container.connectors.use(id, true) }; ConnectorFix.Claude -> onClaude(); ConnectorFix.Retry -> again() } },
        ), order.orEmpty(), pulled, who)
    }
}

/** [open] starts the browser and says whether one did. */
@Composable
fun ConnectorScreen(container: AppContainer, profileId: String, id: String, onBack: () -> Unit, open: ((String) -> Boolean)? = null) {
    val all by container.connectors.state.collectAsState()
    val profiles by container.profiles.state.collectAsState()
    val server by container.projects.state.collectAsState()
    val st = all[profileId] ?: ConnectorsState(loading = true)
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var said by rememberSaveable { mutableStateOf<String?>(null) }
    // The sign-in page is open in the browser: the next time this page is on screen it checks by itself. Kept when Android drops the app meanwhile.
    var away by rememberSaveable { mutableStateOf(false) }
    val c = st.one(id)
    fun check() { said = null; scope.launch { said = container.connectors.check(profileId, id) } }
    LaunchedEffect(profileId, id) { container.connectors.open(profileId, id); container.client.connected.collect { container.connectors.open(profileId, id) } }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (away) {
            away = false; said = null
            // After a restart nothing is loaded yet, and a check needs a server that answers.
            scope.launch { if (container.connectors.state.value[profileId]?.live != true) container.connectors.open(profileId, id); said = container.connectors.check(profileId, id) }
        }
    }
    Column(Modifier.fillMaxSize()) {
        AppHeader(c?.name?.let(ConnectorLogic::name) ?: "Connector", onBack = onBack)
        when {
            c != null -> ConnectorContent(c, st, profiles.profiles.firstOrNull { it.id == profileId }?.name ?: "this profile", said, ConnectorActions(
                onSwitch = { v -> said = null; container.switchConnector(profileId, c, v) },
                onSignIn = {
                    said = null
                    scope.launch {
                        val url = container.connectors.signIn(profileId, id) ?: return@launch
                        // The answer can take a while: never throw a browser over another app the person went to meanwhile.
                        owner.lifecycle.withResumed { if (open?.invoke(url) ?: openInBrowser(ctx, url)) away = true else container.snacks.tryEmit(Snack(ConnectorLogic.NO_BROWSER)) }
                    }
                },
                onCheck = ::check,
                onAlways = { t, v -> container.scope.launch { container.connectors.always(profileId, id, t.name, v) } },
                onFollow = if (server.features.connectorDefault) ({ said = null; container.followDefault(profileId, id) }) else null,
            ))
            st.loading -> Text("Loading…", style = HearthType.body, color = Hearth.colors.textSecondary, modifier = Modifier.padding(16.dp))
            else -> Notice(st.problem ?: "This connector is no longer on the list.", Modifier.padding(16.dp), actions = listOf("Try again" to { scope.launch { container.connectors.open(profileId, id) }; Unit }))
        }
    }
}

/** The person's browser, not an app that also takes claude.ai links: the sign-in ends on a page. */
internal fun openInBrowser(ctx: Context, url: String): Boolean {
    if (ConnectorLogic.signInUrl(url) == null) return false
    val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val browser = Intent(view).apply { selector = Intent(Intent.ACTION_VIEW, Uri.fromParts("https", "", null)).addCategory(Intent.CATEGORY_BROWSABLE) }
    return runCatching { ctx.startActivity(browser) }.isSuccess || runCatching { ctx.startActivity(view) }.isSuccess
}
