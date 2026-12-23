package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.InfoRow
import dev.dickey.hearth.ui.components.SettingsSection

@Composable
fun LicencesScreen(onBack: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        AppHeader("Licenses", onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            SettingsSection(null) {
                InfoRow("Hearth", "Own")
                InfoRow("Jetpack Compose, AndroidX", "Apache 2.0")
                InfoRow("Kotlin, kotlinx", "Apache 2.0")
                InfoRow("OkHttp", "Apache 2.0")
                InfoRow("Mermaid (diagrams, drawn offline)", "MIT")
                InfoRow("Model logos (lobe-icons, LobeHub)", "MIT")
            }
        }
    }
}
