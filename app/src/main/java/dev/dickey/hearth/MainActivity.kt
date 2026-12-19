package dev.dickey.hearth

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
import dev.dickey.hearth.feature.library.ArtifactsScreen
import dev.dickey.hearth.feature.library.FilesScreen
import dev.dickey.hearth.feature.library.ViewerScreen
import dev.dickey.hearth.model.LibraryRef
import dev.dickey.hearth.ui.components.HeaderMenuItem
import dev.dickey.hearth.ui.components.LocalHeaderMenu
import androidx.compose.runtime.CompositionLocalProvider
import dev.dickey.hearth.ui.components.TabBar
import dev.dickey.hearth.ui.theme.TabRoutes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.isImeVisible
import androidx.navigation.compose.currentBackStackEntryAsState
import dev.dickey.hearth.feature.settings.HomeAssistantScreen
import dev.dickey.hearth.feature.brain.AutomationsScreen
import dev.dickey.hearth.feature.brain.BrainScreen
import dev.dickey.hearth.feature.brain.KnowledgeScreen
import dev.dickey.hearth.feature.brain.MemoryScreen
import dev.dickey.hearth.feature.brain.SkillsScreen
import dev.dickey.hearth.feature.chat.ChatScreen
import dev.dickey.hearth.feature.server.ServerScreen
import dev.dickey.hearth.feature.settings.LicencesScreen
import dev.dickey.hearth.feature.settings.SettingsScreen
import dev.dickey.hearth.feature.settings.UpdatesScreen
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
        pendingSession.value = intent?.getStringExtra(Notifier.EXTRA_SESSION)
        widgetIntent(intent)
        setContent {
            val look by container.settings.appearance.collectAsState(Appearance())
            val dark = when (look.theme) { ThemeChoice.Dark -> true; ThemeChoice.Light -> false; ThemeChoice.System -> androidx.compose.foundation.isSystemInDarkTheme() }
            androidx.compose.runtime.DisposableEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
                    navigationBarStyle = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
                )
                onDispose {}
            }
            val profileState by container.profiles.state.collectAsState()
            val profileAccents by container.profiles.accents.collectAsState()
            HearthTheme(look.theme, container.profiles.accentFor(profileState, profileAccents, look.accent)) {
                Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) { HearthNav(container, pendingSession) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(Notifier.EXTRA_SESSION)?.let { pendingSession.value = it }
        widgetIntent(intent)
    }

    /** A tap on a home-screen widget: open that conversation, or start New chat, Live or Transcribe for the current profile. */
    private fun widgetIntent(i: Intent?) {
        i ?: return
        val c = (application as App).container
        i.getStringExtra(dev.dickey.hearth.widget.WidgetIntents.EXTRA_SESSION)?.let { sid -> pendingSession.value = sid; c.scope.launch { runCatching { c.sessions.adopt(sid) } } }
        when (val a = i.getStringExtra(dev.dickey.hearth.widget.WidgetIntents.EXTRA_ACTION)) {
            dev.dickey.hearth.widget.WidgetIntents.NEW -> { pendingSession.value = ""; c.scope.launch { runCatching { c.sessions.startNew() } } }
            dev.dickey.hearth.widget.WidgetIntents.LIVE, dev.dickey.hearth.widget.WidgetIntents.TRANSCRIBE -> { pendingSession.value = ""; c.chatCommand.value = a }
        }
        // Handled once: a rotation or a later launch from the home screen must not repeat it.
        i.removeExtra(dev.dickey.hearth.widget.WidgetIntents.EXTRA_ACTION); i.removeExtra(dev.dickey.hearth.widget.WidgetIntents.EXTRA_SESSION)
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun HearthNav(container: AppContainer, pending: androidx.compose.runtime.MutableState<String?>) {
    val nav = rememberNavController()
    val start = androidx.compose.runtime.remember { if (kotlinx.coroutines.runBlocking { container.settings.serverNow() } != null) "chat" else "server/first" }
    LaunchedEffect(pending.value) { if (pending.value != null) { nav.popBackStack("chat", false); pending.value = null } }
    val route = nav.currentBackStackEntryAsState().value?.destination?.route
    val keyboard = WindowInsets.isImeVisible
    // The ⋯ at the top left of every tab's header: a small menu, Files in it.
    val menu = androidx.compose.runtime.remember(nav) { listOf(HeaderMenuItem("Files") { nav.navigate("files") { launchSingleTop = true } }, HeaderMenuItem("Earlier conversations") { nav.navigate("earlier") { launchSingleTop = true } }) }
    val chatMenu = androidx.compose.runtime.remember(nav, menu) { listOf(HeaderMenuItem("New topic") { container.scope.launch { runCatching { container.sessions.startNew() } } }) + menu }
    // Show in chat: land on the message that made the item (when it is in this conversation).
    val showInChat: (LibraryRef) -> Unit = { ref -> container.chatFocus.value = ref.message; nav.selectTab("chat") }
    val onTab = route in TabRoutes
    Column(Modifier.fillMaxSize()) {
        NavHost(
            nav, startDestination = start, modifier = Modifier.weight(1f),
            enterTransition = { pageEnter() },
            exitTransition = { pageExit() },
            popEnterTransition = { pagePopEnter() },
            popExitTransition = { pagePopExit() },
            predictivePopEnterTransition = { pagePopEnter() },
            predictivePopExitTransition = { pagePopExit() },
        ) {
            composable("server/first") { Page { ServerScreen(container, first = true, onBack = null) { nav.navigate("chat") { popUpTo("server/first") { inclusive = true } } } } }
            composable("server") { Page { ServerScreen(container, first = false, onBack = { nav.popBackStack() }) { } } }
            composable("chat") { TabPage(chatMenu) { ChatScreen(container, onManageProfiles = { nav.navigate("profiles") }, onOpenSettings = { nav.selectTab("settings") }, onOpenStt = { nav.navigate("stt") }) } }
            composable("artifacts") { TabPage(menu) { ArtifactsScreen(container, onOpen = { container.viewing.value = LibraryRef.Artifact(it); nav.navigate("view") }, onShowInChat = showInChat) } }
            composable("brain") { TabPage(menu) { BrainScreen(container) { nav.navigate(it) } } }
            composable("files") { Page { FilesScreen(container, onBack = { nav.popBackStack() }, onOpen = { container.viewing.value = LibraryRef.File(it); nav.navigate("view") }, onShowInChat = showInChat) } }
            composable("view") { Page { ViewerScreen(container, onBack = { nav.popBackStack() }, onShowInChat = showInChat) } }
            composable("settings") { TabPage(menu) { SettingsScreen(container, { nav.navigate("server") }, { nav.navigate("stt") }, { nav.navigate("tts") }, { nav.navigate("ha") }, { nav.navigate("licences") }, { nav.navigate("updates") }, { nav.navigate("profiles") }, { nav.navigate("serverdetails") }, { nav.navigate("providers") }) } }
            composable("earlier") { Page { dev.dickey.hearth.feature.sessions.EarlierScreen(container, { nav.popBackStack() }, { nav.selectTab("chat") }) } }
            composable("profiles") { Page { dev.dickey.hearth.feature.profiles.ProfilesScreen(container, { nav.popBackStack() }) { nav.navigate("profile/$it") } } }
            composable("profile/{id}") { e -> Page { dev.dickey.hearth.feature.profiles.ProfileDetailScreen(container, e.arguments?.getString("id").orEmpty()) { nav.popBackStack() } } }
            composable("providers") { Page { dev.dickey.hearth.feature.profiles.ProvidersScreen(container, { nav.popBackStack() }, { nav.navigate("provider/$it") }, { nav.navigate("provideradd") }) } }
            composable("provideradd") { Page { dev.dickey.hearth.feature.profiles.ProviderAddScreen(container) { nav.popBackStack() } } }
            composable("provider/{id}") { e -> Page { dev.dickey.hearth.feature.profiles.ProviderEditScreen(container, e.arguments?.getString("id").orEmpty()) { nav.popBackStack() } } }
            composable("serverdetails") { Page { dev.dickey.hearth.feature.profiles.ServerDetailsScreen(container) { nav.popBackStack() } } }
            composable("memory") { Page { MemoryScreen(container) { nav.popBackStack() } } }
            composable("skills") { Page { SkillsScreen(container) { nav.popBackStack() } } }
            composable("automations") { Page { AutomationsScreen(container) { nav.popBackStack() } } }
            composable("knowledge") { Page { KnowledgeScreen(container) { nav.popBackStack() } } }
            composable("stt") { Page { SttScreen(container) { nav.popBackStack() } } }
            composable("tts") { Page { TtsScreen(container) { nav.popBackStack() } } }
            composable("ha") { Page { HomeAssistantScreen(container.ha) { nav.popBackStack() } } }
            composable("updates") { Page { UpdatesScreen(container) { nav.popBackStack() } } }
            composable("licences") { Page { LicencesScreen { nav.popBackStack() } } }
        }
        // Back from a tab's root goes to Chat (the stack is [chat, tab]); back on Chat leaves the app.
        if (onTab && !keyboard) TabBar(route, onSelect = { nav.selectTab(it.route) })
    }
}

/** A tab's page: the usual slide-in page, with the header menu switched on. */
@Composable
private fun androidx.compose.animation.AnimatedContentScope.TabPage(menu: List<HeaderMenuItem>, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalHeaderMenu provides menu) { Page { content() } }
}

/** Switch tab: Chat is the root of the stack, every other tab sits on top of it, one at a time. */
fun NavHostController.selectTab(route: String) {
    if (currentDestination?.route == route) return
    if (route == "chat") { popBackStack("chat", false); return }
    navigate(route) { popUpTo("chat") { inclusive = false }; launchSingleTop = true }
}
