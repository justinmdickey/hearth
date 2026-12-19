package dev.dickey.hearth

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
import dev.dickey.hearth.feature.settings.AccessScreen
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
            HearthTheme(look.theme, look.accent) {
                Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) { HearthNav(container, pendingSession) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(Notifier.EXTRA_SESSION)?.let { pendingSession.value = it }
    }
}

@Composable
fun HearthNav(container: AppContainer, pending: androidx.compose.runtime.MutableState<String?>) {
    val nav = rememberNavController()
    val start = androidx.compose.runtime.remember { if (kotlinx.coroutines.runBlocking { container.settings.serverNow() } != null) "chat" else "server/first" }
    LaunchedEffect(pending.value) { if (pending.value != null) { nav.popBackStack("chat", false); pending.value = null } }
    NavHost(
        nav, startDestination = start,
        enterTransition = { pageEnter() },
        exitTransition = { pageExit() },
        popEnterTransition = { pagePopEnter() },
        popExitTransition = { pagePopExit() },
        predictivePopEnterTransition = { pagePopEnter() },
        predictivePopExitTransition = { pagePopExit() },
    ) {
        composable("server/first") { Page { ServerScreen(container, first = true, onBack = null) { nav.navigate("chat") { popUpTo("server/first") { inclusive = true } } } } }
        composable("server") { Page { ServerScreen(container, first = false, onBack = { nav.popBackStack() }) { } } }
        composable("chat") { Page { ChatScreen(container, onBrain = { nav.navigate("brain") }, onOpenSettings = { nav.navigate("settings") }) } }
        composable("brain") { Page { BrainScreen(container, { nav.popBackStack() }) { nav.navigate(it) } } }
        composable("memory") { Page { MemoryScreen(container) { nav.popBackStack() } } }
        composable("skills") { Page { SkillsScreen(container) { nav.popBackStack() } } }
        composable("automations") { Page { AutomationsScreen(container) { nav.popBackStack() } } }
        composable("knowledge") { Page { KnowledgeScreen(container) { nav.popBackStack() } } }
        composable("settings") { Page { SettingsScreen(container, { nav.popBackStack() }, { nav.navigate("server") }, { nav.navigate("stt") }, { nav.navigate("tts") }, { nav.navigate("access") }, { nav.navigate("licences") }, { nav.navigate("updates") }) } }
        composable("stt") { Page { SttScreen(container) { nav.popBackStack() } } }
        composable("tts") { Page { TtsScreen(container) { nav.popBackStack() } } }
        composable("access") { Page { AccessScreen(container.access, container.ha, { nav.navigate("ha") }) { nav.popBackStack() } } }
        composable("ha") { Page { HomeAssistantScreen(container.ha) { nav.popBackStack() } } }
        composable("updates") { Page { UpdatesScreen(container) { nav.popBackStack() } } }
        composable("licences") { Page { LicencesScreen { nav.popBackStack() } } }
    }
}
