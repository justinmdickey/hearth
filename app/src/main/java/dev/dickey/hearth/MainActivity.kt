package dev.dickey.hearth

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.dickey.hearth.ui.theme.Page
import dev.dickey.hearth.ui.theme.pageEnter
import dev.dickey.hearth.ui.theme.pageExit
import dev.dickey.hearth.ui.theme.pagePopEnter
import dev.dickey.hearth.ui.theme.pagePopExit
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import dev.dickey.hearth.data.Appearance
import dev.dickey.hearth.feature.library.ViewerScreen
import dev.dickey.hearth.model.LibraryRef
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.navigation.compose.currentBackStackEntryAsState
import dev.dickey.hearth.feature.settings.HomeAssistantScreen
import dev.dickey.hearth.feature.brain.AutomationPage
import dev.dickey.hearth.feature.brain.BrainScreen
import dev.dickey.hearth.feature.brain.KnowledgeScreen
import dev.dickey.hearth.feature.brain.MemoryScreen
import dev.dickey.hearth.feature.brain.SkillsScreen
import dev.dickey.hearth.feature.chat.ChatScreen
import dev.dickey.hearth.feature.server.ServerScreen
import dev.dickey.hearth.feature.settings.LicencesScreen
import dev.dickey.hearth.feature.settings.SettingsScreen
import dev.dickey.hearth.feature.settings.SttScreen
import dev.dickey.hearth.feature.settings.TtsScreen
import dev.dickey.hearth.notify.Notifier
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice

class MainActivity : ComponentActivity() {
    private val pendingSession = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as App).container
        pendingSession.value = Notifier.takeSession(intent)
        // Opened from a notification: Back from that chat leads to its profile's Inbox (where the server has one).
        pendingSession.value?.let { container.inboxReturn.value = it }
        pendingSession.value?.let { sid -> container.scope.launch { runCatching { container.openAcrossProfiles(sid) } } }
        widgetIntent(intent)
        // A share is taken once: not again when the phone turns, or when the app is opened from the recent apps.
        if (savedInstanceState == null) shareIntent(intent)
        setContent {
            val look by container.settings.appearance.collectAsState(Appearance())
            val profileState by container.profiles.state.collectAsState()
            val profileAccents by container.profiles.accents.collectAsState()
            // A layout of Home may bring a theme and an accent; what the person chose since then wins.
            val layoutState by container.layout.state.collectAsState()
            val home = layoutState.of(profileState.active)
            val theme = home.theme(look.theme)
            val dark = when (theme) { ThemeChoice.Dark -> true; ThemeChoice.Light -> false; ThemeChoice.System -> androidx.compose.foundation.isSystemInDarkTheme() }
            androidx.compose.runtime.DisposableEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
                    navigationBarStyle = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
                )
                onDispose {}
            }
            HearthTheme(theme, home.accent(container.profiles.accentFor(profileState, profileAccents, look.accent))) {
                Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    // A link to an older chat: it opens over whatever page is there, or a line says why not.
                    val openChat = androidx.compose.runtime.remember { { l: dev.dickey.hearth.feature.chat.ChatLink ->
                        container.scope.launch { val no = dev.dickey.hearth.feature.chat.ChatLinks.open(container, l); if (no == null) pendingSession.value = l.chat else container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(no)) }; Unit
                    } }
                    androidx.compose.runtime.CompositionLocalProvider(dev.dickey.hearth.feature.chat.LocalOpenChat provides openChat) { HearthNav(container, pendingSession) }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Notifier.takeSession(intent)?.let { sid -> pendingSession.value = sid; val c = (application as App).container; c.inboxReturn.value = sid; c.scope.launch { runCatching { c.openAcrossProfiles(sid) } } }
        widgetIntent(intent)
        shareIntent(intent)
    }

    /** Another app shares something: the sheet asks where to, whatever page is open. */
    private fun shareIntent(i: Intent?) {
        if (i == null || i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val c = (application as App).container
        val s = dev.dickey.hearth.feature.share.ShareLogic.read(i, packageName)
        if (s != null) c.shared.value = s
        else if (i.action == Intent.ACTION_SEND || i.action == Intent.ACTION_SEND_MULTIPLE) c.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack("Nothing to add"))
        if (s != null) i.action = Intent.ACTION_MAIN
    }

    /** A tap on a home-screen widget or a notification: open that chat, or start New chat, Live or Transcribe. */
    private fun widgetIntent(i: Intent?) {
        i ?: return
        val c = (application as App).container
        i.getStringExtra(dev.dickey.hearth.widget.WidgetIntents.EXTRA_SESSION)?.let { sid -> pendingSession.value = sid; c.scope.launch { runCatching { c.openAcrossProfiles(sid) } } }
        // 1.13: New chat from the widget opens the empty new chat; no session is made until the first message.
        when (val a = i.getStringExtra(dev.dickey.hearth.widget.WidgetIntents.EXTRA_ACTION)) {
            dev.dickey.hearth.widget.WidgetIntents.NEW -> { pendingSession.value = ""; c.scope.launch { runCatching { c.newPlainChat() } } }
            dev.dickey.hearth.widget.WidgetIntents.LIVE, dev.dickey.hearth.widget.WidgetIntents.TRANSCRIBE -> { pendingSession.value = ""; c.chatCommand.value = a }
        }
        // Handled once: a rotation or a later launch from the home screen must not repeat it.
        i.removeExtra(dev.dickey.hearth.widget.WidgetIntents.EXTRA_ACTION); i.removeExtra(dev.dickey.hearth.widget.WidgetIntents.EXTRA_SESSION)
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun HearthNav(container: AppContainer, pending: androidx.compose.runtime.MutableState<String?>) {
    val nav = rememberNavController()
    val drawer = androidx.compose.material3.rememberDrawerState(androidx.compose.material3.DrawerValue.Closed)
    val scope = androidx.compose.runtime.rememberCoroutineScope { kotlinx.coroutines.Dispatchers.Main.immediate }
    val start = androidx.compose.runtime.remember { if (kotlinx.coroutines.runBlocking { container.settings.serverNow() } != null) "chat" else "server/first" }
    // The chat screen under a project's page is to show this again (see fromProject).
    var under by androidx.compose.runtime.remember { mutableStateOf<dev.dickey.hearth.feature.projects.ProjectReturn.Under?>(null) }
    LaunchedEffect(pending.value) { if (pending.value != null) { under = null; container.projectReturn.value = null; nav.popBackStack("chat", false); drawer.close(); pending.value = null } }
    val route = nav.currentBackStackEntryAsState().value?.destination?.route
    val chats by container.chatIndex.chats.collectAsState()
    val current by container.sessions.current.collectAsState()
    val sessions by container.sessions.sessions.collectAsState()
    val link by container.client.state.collectAsState()
    val chatsLoaded by container.chatIndex.loaded.collectAsState()
    val chatsProblem by container.chatIndex.problem.collectAsState()
    val chatsListed = dev.dickey.hearth.feature.shell.ListNow.of(chatsLoaded, chatsProblem, link)
    val waiting = sessions.count { it.status == "needs_input" }
    var longChat by androidx.compose.runtime.remember { mutableStateOf<dev.dickey.hearth.data.ChatSummary?>(null) }
    var renaming by androidx.compose.runtime.remember { mutableStateOf<dev.dickey.hearth.data.ChatSummary?>(null) }

    var showProfiles by androidx.compose.runtime.remember { mutableStateOf(false) }
    // 1.29: projects. On a server without them `available` is false and nothing below shows.
    val projectsState by container.projects.state.collectAsState()
    val draftProject by container.draftProject.collectAsState()
    var longProject by androidx.compose.runtime.remember { mutableStateOf<String?>(null) }
    var newProject by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var makingId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    fun page(to: String) { scope.launch { drawer.close(); nav.navigate(to) { launchSingleTop = true } } }
    val inboxNow by container.inbox.state.collectAsState()
    val inboxReturn by container.inboxReturn.collectAsState()
    val projectReturn by container.projectReturn.collectAsState()
    val blanks by container.sessions.blanks.collectAsState()
    fun openChat(id: String, message: String?, fromInbox: Boolean = false) { under = null; container.projectReturn.value = null; container.inboxReturn.value = if (fromInbox) id else null; scope.launch { container.sessions.openChat(id); container.chatFocus.value = message?.let { dev.dickey.hearth.feature.chat.ChatLink(id, it) }; nav.popBackStack("chat", false); drawer.close() } }
    // 1.13.1: the keyboard never follows you out of the chat or into the drawer. Focus is cleared on every page change and when the drawer opens.
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(route) { focusManager.clearFocus(); keyboard?.hide() }
    DrawerKeyboardGuard(drawer)
    val profileState by container.profiles.state.collectAsState()
    // Between a switch and the new list nothing of the other profile may show.
    val inboxState = inboxNow.of(profileState.active)
    val layouts by container.layout.state.collectAsState()
    val layoutNow = layouts.of(profileState.active)
    val profileAccents by container.profiles.accents.collectAsState()
    LaunchedEffect(link) { if (link == dev.dickey.hearth.net.LinkState.Connected) container.profiles.refresh() }
    val profileUi = if (profileState.available == true && profileState.profiles.any { !it.archived }) {
        val appWide = container.settings.appearance.collectAsState(dev.dickey.hearth.data.Appearance()).value.accent
        fun item(p: dev.dickey.hearth.model.Profile) = dev.dickey.hearth.feature.profiles.ProfileItem(p.id, p.name, androidx.compose.ui.graphics.Color((profileAccents[p.id] ?: dev.dickey.hearth.data.ProfileAccents.defaultFor(p, appWide)).value), p.topicCount, p.icon)
        val items = profileState.profiles.filter { !it.archived }.map(::item)
        profileState.current?.let { cur ->
            dev.dickey.hearth.feature.profiles.ProfileUi(item(cur), items,
                onSwitch = { id -> scope.launch { if (container.switchProfile(id)) { under = null; nav.popBackStack("chat", false); drawer.close() } } },
                onManage = { page("profiles") }, needs = if (inboxState.available) inboxState.otherNeeds else emptySet())
        }
    } else null

    // A tap on a project opens its page, with its chats and New chat.
    fun openProject(p: dev.dickey.hearth.model.Project) = page("project/${p.id}")
    /** From the project's page into a chat ([chat] null = a new one). What lay under the page is kept for Back. */
    fun fromProject(project: String, chat: String?) {
        val trail = listOf("inbox", "projects", "projects/archived").filter { r -> runCatching { nav.getBackStackEntry(r) }.isSuccess } + "project/$project"
        val was = under ?: dev.dickey.hearth.feature.projects.ProjectReturn.Under(current, draftProject, inboxReturn)
        val back = dev.dickey.hearth.feature.projects.ProjectReturn(project, chat, trail, was)
        if (chat != null) { openChat(chat, null); container.projectReturn.value = back; return }
        under = null; container.inboxReturn.value = null
        scope.launch { container.newProjectChat(project); container.projectReturn.value = back.copy(blanks = container.sessions.blanks.value); nav.popBackStack("chat", false); drawer.close() }
    }
    // Back on the project's page: under it lies again what the menu was opened from. Changed once the chat is out of sight.
    LaunchedEffect(under, route) {
        val was = under ?: return@LaunchedEffect
        if (route != "chat") nav.currentBackStackEntry?.lifecycle?.currentStateFlow?.first { it == androidx.lifecycle.Lifecycle.State.RESUMED }
        if (was.id != null) container.sessions.openChat(was.id) else if (was.draft != null) container.newProjectChat(was.draft) else container.sessions.blank()
        container.inboxReturn.value = was.inbox; under = null
    }
    val plainChats = if (projectsState.available) chats.filter { it.projectId == null } else chats
    val drawerProjects = if (projectsState.available) {
        val ordered = dev.dickey.hearth.feature.projects.ProjectLogic.order(projectsState.projects)
        dev.dickey.hearth.feature.shell.DrawerProjects(
            ordered.take(dev.dickey.hearth.feature.projects.ProjectLogic.MENU_PROJECTS), currentId = chats.firstOrNull { it.id == current }?.projectId ?: draftProject,
            note = projectsState.problem ?: if (!projectsState.features.projectsReady) projectsState.features.projectsReason else null,
            onOpen = { openProject(it) }, onLong = { longProject = it.id }, onNew = { newProject = "menu" }, allChats = chats, total = ordered.size, onAll = { page("projects") },
            all = ordered, archived = projectsState.archived.orEmpty(), onSearch = { if (projectsState.archived == null) scope.launch { container.projects.loadArchived() } },
            listed = dev.dickey.hearth.feature.shell.ListNow.of(projectsState.loaded, projectsState.problem, link),
        )
    } else null
    // Show in chat: open the chat that made the item and land on its message.
    val showInChat: (LibraryRef) -> Unit = { ref -> ref.session?.let { openChat(it, ref.message) } }
    val drawerActions = dev.dickey.hearth.feature.shell.DrawerActions(
        onOpenChat = { id, m -> openChat(id, m) }, onLongChat = { longChat = it },
        onFiles = { page("files") }, onBrain = { page("brain") }, onControls = { page("controls") }, onSettings = { page("settings") },
        onRetry = { container.retryLists() },
    )
    // Chats with a message shown as not sent get a quiet mark; a line about a removed message is said once, then goes when the drawer closes.
    val sendChanges by container.sendLedger.changes.collectAsState()
    val notSent = androidx.compose.runtime.remember(sendChanges, link) { container.sendLedger.notSentChats(container.client.address) }
    val sendNote by container.sendHub.note.collectAsState()
    var sendNoteShown by androidx.compose.runtime.remember { mutableStateOf(false) }
    LaunchedEffect(drawer.isOpen, sendNote) { if (drawer.isOpen && sendNote != null) sendNoteShown = true else if (!drawer.isOpen && sendNoteShown) { sendNoteShown = false; container.sendHub.noteSeen() } }
    androidx.compose.material3.ModalNavigationDrawer(
        drawerState = drawer, gesturesEnabled = route == "chat" || drawer.isOpen,
        drawerContent = {
            androidx.compose.material3.ModalDrawerSheet(drawerContainerColor = dev.dickey.hearth.ui.theme.Hearth.colors.surface, drawerShape = androidx.compose.ui.graphics.RectangleShape, windowInsets = WindowInsets(0)) {
                dev.dickey.hearth.feature.shell.DrawerPanel(plainChats, current, waiting, link == dev.dickey.hearth.net.LinkState.Connected, drawerActions, search = { container.chatIndex.search(it) }, profile = profileUi, onProfile = { showProfiles = true }, projects = drawerProjects, notSent = notSent, note = sendNote,
                    inbox = dev.dickey.hearth.feature.inbox.drawerInbox(inboxState, route == "inbox", dev.dickey.hearth.feature.inbox.InboxLogic.notSent(notSent, chats, inboxState).size) { page("inbox") },
                    arranged = dev.dickey.hearth.feature.home.MenuNow(profileState.active, layoutNow.shown?.menu), listed = chatsListed)
            }
        },
    ) {
        Box(Modifier.fillMaxSize()) {
        NavHost(
            nav, startDestination = start, modifier = Modifier.fillMaxSize(),
            enterTransition = { pageEnter() },
            exitTransition = { pageExit() },
            popEnterTransition = { pagePopEnter() },
            popExitTransition = { pagePopExit() },
            predictivePopEnterTransition = { pagePopEnter() },
            predictivePopExitTransition = { pagePopExit() },
        ) {
            composable("server/first") { Page { ServerScreen(container, first = true, onBack = null) { nav.navigate("chat") { popUpTo("server/first") { inclusive = true } } } } }
            composable("server") { Page { ServerScreen(container, first = false, onBack = { nav.popBackStack() }) { } } }
            composable("inbox") { Page {
                dev.dickey.hearth.feature.inbox.InboxRoute(container, onMenu = { scope.launch { drawer.open() } }, onOpenChat = { openChat(it, null, fromInbox = true) }, covered = !drawer.isClosed || drawer.isAnimationRunning)
                // The drawer opens over this page: Back closes it first, not the page.
                androidx.activity.compose.BackHandler(enabled = drawer.isOpen) { scope.launch { drawer.close() } }
            } }
            composable("chat") { Page {
                // A chat opened from the Inbox or from a notification: Back shows the Inbox of the profile it is in.
                // Declared before the chat, so the chat's own uses of Back come first.
                androidx.activity.compose.BackHandler(enabled = !drawer.isOpen && dev.dickey.hearth.feature.inbox.InboxLogic.backToInbox(inboxReturn != null && inboxReturn == current, inboxState.available)) {
                    container.inboxReturn.value = null; nav.navigate("inbox") { launchSingleTop = true }
                }
                val toProject = projectReturn?.takeIf { it.holds(current, draftProject, blanks, chats.firstOrNull { c -> c.id == current }) }
                androidx.activity.compose.BackHandler(enabled = !drawer.isOpen && toProject != null) {
                    toProject?.let { r -> container.projectReturn.value = null; under = r.under; r.trail.forEach { nav.navigate(it) { launchSingleTop = true } } }
                }
                ChatScreen(container, dev.dickey.hearth.feature.chat.ShellActions(profile = profileUi, openProfiles = { showProfiles = true }, openDrawer = { scope.launch { drawer.open() } }, openSettings = { page("settings") }, openStt = { nav.navigate("stt") }, go = { nav.navigate(it) }, makeProject = { makingId = it }, openChat = { cid, inbox -> openChat(cid, null, fromInbox = inbox) }, openProject = { openProject(it) })) } }
            composable("files") { Page { dev.dickey.hearth.feature.library.FilesPage(container, onBack = { nav.popBackStack() }, onOpenPage = { container.viewing.value = LibraryRef.Artifact(it); nav.navigate("view") }, onOpenFile = { container.viewing.value = LibraryRef.File(it); nav.navigate("view") }, onShowInChat = showInChat) } }
            composable("view") { Page { ViewerScreen(container, onBack = { nav.popBackStack() }, onShowInChat = showInChat) } }
            composable("brain") { Page { BrainScreen(container, { nav.popBackStack() }) { nav.navigate(it) } } }
            composable("memory") { Page { MemoryScreen(container) { nav.popBackStack() } } }
            composable("knowledge") { Page { KnowledgeScreen(container) { nav.popBackStack() } } }
            composable("skills") { Page { SkillsScreen(container) { nav.popBackStack() } } }
            composable("controls") { Page { dev.dickey.hearth.feature.shell.ControlsPage(container, { nav.popBackStack() }) { nav.navigate(it) } } }
            composable("connector/{id}") { e -> Page { dev.dickey.hearth.feature.shell.ConnectorPage(container, e.arguments?.getString("id").orEmpty(), { nav.popBackStack() }) { nav.navigate("ha") } } }
            composable("approvals") { Page { dev.dickey.hearth.feature.shell.ApprovalsPage(container, { nav.popBackStack() }) { id -> openChat(id, null) } } }
            composable("automation/{id}") { e -> Page { AutomationPage(container, e.arguments?.getString("id").orEmpty(), { nav.popBackStack() }) { id -> openChat(id, null) } } }
            composable("profiles") { Page { dev.dickey.hearth.feature.profiles.ProfilesScreen(container, { nav.popBackStack() }) { nav.navigate("profile/$it") } } }
            composable("profile/{id}") { e -> Page { dev.dickey.hearth.feature.profiles.ProfileDetailScreen(container, e.arguments?.getString("id").orEmpty(), { nav.popBackStack() }) { nav.navigate(it) } } }
            composable("profile/{id}/claude") { e -> Page { dev.dickey.hearth.feature.profiles.ClaudeAccountScreen(container, e.arguments?.getString("id").orEmpty(), { nav.navigate(dev.dickey.hearth.feature.profiles.connectorsRoute(e.arguments?.getString("id").orEmpty())) }) { nav.popBackStack() } } }
            composable("profile/{id}/connectors") { e -> Page { val pid = e.arguments?.getString("id").orEmpty(); dev.dickey.hearth.feature.profiles.ConnectorsScreen(container, pid, { nav.popBackStack() }, { p -> nav.navigate("profile/" + android.net.Uri.encode(p) + "/claude") }) { p, c -> nav.navigate(dev.dickey.hearth.feature.profiles.connectorsRoute(p, c)) } } }
            composable("profile/{id}/connectors/{connector}") { e -> Page { dev.dickey.hearth.feature.profiles.ConnectorScreen(container, e.arguments?.getString("id").orEmpty(), e.arguments?.getString("connector").orEmpty(), { nav.popBackStack() }) } }
            composable("projects") { Page { dev.dickey.hearth.feature.projects.AllProjectsRoute(container, { nav.popBackStack() }, { openProject(it) }, { newProject = "menu" }) { nav.navigate(it) } } }
            composable("projects/archived") { Page { dev.dickey.hearth.feature.projects.ArchivedRoute(container, { nav.popBackStack() }) { nav.navigate(it) } } }
            composable("project/{id}") { e -> Page { dev.dickey.hearth.feature.projects.ProjectRoute(container, e.arguments?.getString("id").orEmpty(), { nav.popBackStack() }, { fromProject(e.arguments?.getString("id").orEmpty(), it) }, { p -> fromProject(p.id, null) }) { nav.navigate(it) } } }
            composable("project/{id}/agents") { e -> Page { dev.dickey.hearth.feature.projects.AgentsRoute(container, e.arguments?.getString("id").orEmpty()) { nav.popBackStack() } } }
            composable("changes/{id}") { e -> Page { dev.dickey.hearth.feature.projects.ChangesRoute(container, e.arguments?.getString("id").orEmpty(), { nav.popBackStack() }) { nav.navigate(it) } } }
            composable("changes/{id}/file?path={path}", arguments = listOf(androidx.navigation.navArgument("path") { defaultValue = "" })) { e -> Page { dev.dickey.hearth.feature.projects.ChangeFileRoute(container, e.arguments?.getString("id").orEmpty(), e.arguments?.getString("path").orEmpty()) { nav.popBackStack() } } }
            composable("checks/{id}") { e -> Page { dev.dickey.hearth.feature.projects.ChecksRoute(container, e.arguments?.getString("id").orEmpty(), { nav.popBackStack() }) { nav.navigate(it) } } }
            composable("profile/{id}/instructions") { e -> Page { dev.dickey.hearth.feature.projects.InstructionsRoute(container, e.arguments?.getString("id").orEmpty()) { nav.popBackStack() } } }
            composable("profile/{id}/live") { e -> Page { dev.dickey.hearth.feature.live.LiveCardsScreen(container, e.arguments?.getString("id").orEmpty()) { nav.popBackStack() } } }
            composable("settings") { Page { SettingsScreen(container, { nav.popBackStack() }, { nav.navigate("server") }, { nav.navigate("stt") }, { nav.navigate("tts") }, { nav.navigate("licences") }, { nav.navigate("providers") }, onHidden = { nav.navigate("hidden") }, onProfiles = { nav.navigate("profiles") }, onDeleted = { nav.navigate("deleted") }) } }
            composable("hidden") { Page { dev.dickey.hearth.feature.shell.HiddenMenuPage(layoutNow.shown?.menu?.hidden.orEmpty().sorted(), { nav.navigate(it.name.lowercase()) }) { nav.popBackStack() } } }
            composable("chats") { Page { dev.dickey.hearth.feature.shell.ChatsPage(plainChats, current, drawerActions, notSent, listed = chatsListed) { nav.popBackStack() } } }
            composable("deleted") { Page { dev.dickey.hearth.feature.settings.DeletedChatsRoute(container) { nav.popBackStack() } } }
            composable("providers") { Page { dev.dickey.hearth.feature.profiles.ProvidersScreen(container, { nav.popBackStack() }, { nav.navigate("provider/$it") }, { nav.navigate("provideradd") }) } }
            composable("provideradd") { Page { dev.dickey.hearth.feature.profiles.ProviderAddScreen(container) { nav.popBackStack() } } }
            composable("provider/{id}") { e -> Page { dev.dickey.hearth.feature.profiles.ProviderEditScreen(container, e.arguments?.getString("id").orEmpty()) { nav.popBackStack() } } }
            composable("serverdetails") { Page { dev.dickey.hearth.feature.profiles.ServerDetailsScreen(container) { nav.popBackStack() } } }
            composable("stt") { Page { SttScreen(container, { nav.navigate("sttprovider") }) { nav.popBackStack() } } }
            composable("sttprovider") { Page { dev.dickey.hearth.feature.profiles.ProviderAddScreen(container, container::addedForSpeech) { nav.popBackStack() } } }
            composable("tts") { Page { TtsScreen(container) { nav.popBackStack() } } }
            composable("ha") { Page { HomeAssistantScreen(container.ha) { nav.popBackStack() } } }
            composable("licences") { Page { LicencesScreen { nav.popBackStack() } } }
        }
        dev.dickey.hearth.feature.shell.SnackLayer(container.snacks, Modifier.align(androidx.compose.ui.Alignment.BottomCenter))
        }
    }
    if (showProfiles && profileUi != null) dev.dickey.hearth.feature.profiles.ProfileSheet(profileUi) { showProfiles = false }
    val shared by container.shared.collectAsState()
    if (route != null && route != "server/first") shared?.let { s ->
        dev.dickey.hearth.feature.share.ShareSheet(container, s, profileUi?.items.orEmpty(), profileState.active) { scope.launch { nav.popBackStack("chat", false); drawer.close() } }
    }
    // Long press on a drawer row: Pin / Rename / Delete (with Undo).
    longChat?.let { c ->
        dev.dickey.hearth.feature.shell.ChatActionsSheet(c, null,
            onPin = { longChat = null; scope.launch { container.chatIndex.setPinned(c.id, !c.pinned) } },
            onRename = { longChat = null; renaming = c },
            onDelete = { longChat = null; container.deleteChat(c.id, c.title, reopen = false) },
            onDismiss = { longChat = null },
            onMakeProject = if (projectsState.available && c.projectId == null && c.kind == dev.dickey.hearth.data.ChatKind.Chat) ({ longChat = null; makingId = c.id }) else null)
    }
    dev.dickey.hearth.feature.projects.ProjectOptions(container, longProject?.let { projectsState.byId(it) }, onPage = { page("project/${it.id}") }, onDismiss = { longProject = null },
        afterArchive = { val gone = longProject; if (gone != null && (chats.firstOrNull { it.id == current }?.projectId == gone || draftProject == gone)) scope.launch { container.sessions.blank() } })
    newProject?.let { step ->
        if (projectsState.available) dev.dickey.hearth.feature.projects.NewProjectSheets(container, step, onStep = { newProject = it },
            onIdea = { scope.launch { container.sessions.blank(); nav.popBackStack("chat", false); drawer.close() } }, onArchived = { page("projects/archived") }, onOpenProject = { openProject(it) },
            onAdded = { p -> if (dev.dickey.hearth.feature.projects.startsInChat(p)) scope.launch { container.projectReturn.value = null; container.newProjectChat(p.id); nav.popBackStack("chat", false); drawer.close() } else openProject(p) })
    }
    makingId?.let { cid -> chats.firstOrNull { it.id == cid }?.let { c -> dev.dickey.hearth.feature.projects.MakeProjectSheet(container, c, onDismiss = { makingId = null }, onMade = { openChat(cid, null) }) } }
    renaming?.let { c -> dev.dickey.hearth.ui.components.EditDialog("Rename", c.title, onSave = { t -> renaming = null; scope.launch { container.chatIndex.rename(c.id, t) } }, onDismiss = { renaming = null }) }
}

/** The keyboard never rides along with the drawer: focus is dropped and the IME hidden on the first pixel of a swipe, when it is told to open, and once it is open. */
@Composable
fun DrawerKeyboardGuard(drawer: androidx.compose.material3.DrawerState) {
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(drawer) {
        var last: Float? = null
        androidx.compose.runtime.snapshotFlow { drawer.currentOffset }.collect { o -> if (last != null && o != last) { focusManager.clearFocus(); keyboard?.hide() }; last = o }
    }
    LaunchedEffect(drawer.targetValue, drawer.currentValue) {
        if (drawer.targetValue == androidx.compose.material3.DrawerValue.Open || drawer.currentValue == androidx.compose.material3.DrawerValue.Open) { focusManager.clearFocus(); keyboard?.hide() }
    }
}
