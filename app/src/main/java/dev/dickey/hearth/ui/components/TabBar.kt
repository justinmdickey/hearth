package dev.dickey.hearth.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dickey.hearth.ui.theme.Hearth

enum class HearthTab(val route: String, val label: String, val icon: ImageVector) {
    Chat("chat", "Chat", HIcons.Chat),
    Artifacts("artifacts", "Artifacts", HIcons.Artifacts),
    Brain("brain", "Brain", HIcons.Arch),
    Settings("settings", "Settings", HIcons.Gear),
}

/** Stereo's bar: 60 dp, a hairline on top, icon over a 12 sp word. Selected is accent, the rest text-secondary. */
@Composable
fun TabBar(current: String?, onSelect: (HearthTab) -> Unit, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    Column(modifier.fillMaxWidth().background(c.background)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.hairline))
        Row(Modifier.fillMaxWidth().height(60.dp)) {
            HearthTab.entries.forEach { t ->
                val on = t.route == current
                val tint = if (on) c.accentText else c.textSecondary
                Column(
                    Modifier.weight(1f).fillMaxSize().clickable { onSelect(t) }.semantics { role = Role.Tab; selected = on },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                ) {
                    HIcon(t.icon, null, tint)
                    Text(t.label, color = tint, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
        }
    }
}
