package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.model.CommandEntry
import dev.dickey.hearth.model.Panel
import dev.dickey.hearth.ui.components.Dot
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** 1.15: the sheet a command (or the model chip) opened over the chat. */
sealed interface ChatSheet {
    data object Model : ChatSheet
    data object Effort : ChatSheet
    data object Context : ChatSheet
    data class Panel(val name: String) : ChatSheet
}

/** A usage or status panel while it loads, once loaded, or the line saying why it couldn't be. */
data class PanelUi(val name: String, val title: String, val panel: Panel? = null, val error: String? = null) {
    val loading get() = panel == null && error == null
}

private const val ROW_DP = 48
private const val MAX_ROWS = 5

/** The slash popup: one 48 dp row per command, the top match on accent-muted, at most five rows and then it scrolls. */
@Composable
fun SlashPopup(suggestions: List<CommandEntry>, onTap: (CommandEntry) -> Unit, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.raised).heightIn(max = (ROW_DP * MAX_ROWS).dp).verticalScroll(rememberScrollState())) {
        suggestions.forEachIndexed { i, cmd ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = ROW_DP.dp).then(if (i == 0) Modifier.background(c.accentMuted) else Modifier)
                    .clickable(role = Role.Button, onClickLabel = cmd.slash) { onTap(cmd) }.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(cmd.slash, style = HearthType.rowTitle.copy(fontWeight = FontWeight.Medium), color = c.text, maxLines = 1)
                Text(cmd.description, style = HearthType.body, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                SlashCommands.sourceTag(cmd)?.let { Text(it, style = HearthType.caption, color = c.textMuted, maxLines = 1) }
            }
        }
    }
}

/** The plan-limit warning: one caption line with the warning dot, above the composer. */
@Composable
fun RateLimitLine(text: String) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 28.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Dot(c.warning)
        Text(text, style = HearthType.caption, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuietSheet(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { focus.clearFocus(); keyboard?.hide() }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Hearth.colors.background) { content() }
}

/** `/effort`: the current model's levels; a tap sets it and closes. */
@Composable
fun EffortSheet(levels: List<String>, current: String?, model: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) =
    QuietSheet(onDismiss) { EffortContent(levels, current, model, onPick) }

@Composable
fun EffortContent(levels: List<String>, current: String?, model: String?, onPick: (String) -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Effort", style = HearthType.title, color = c.text, modifier = Modifier.padding(start = 8.dp))
        if (model != null) Text("How hard $model thinks before it answers", style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(start = 8.dp, bottom = 8.dp))
        levels.forEach { l ->
            val on = l == current
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(if (on) c.accentMuted else c.surface)
                    .clickable(role = Role.Button, onClickLabel = "Use ${EffortLogic.label(l)}") { onPick(l) }.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(EffortLogic.label(l), style = HearthType.rowTitle, color = c.text, modifier = Modifier.weight(1f))
                if (on) Text("✓", style = HearthType.rowTitle, color = c.accentText)
            }
        }
    }
}

/** `/usage` and `/status`: the server's layout through the same `ui` renderer as replies, else its plain text. */
@Composable
fun PanelSheet(state: PanelUi, onDismiss: () -> Unit) = QuietSheet(onDismiss) { PanelContent(state) }

@Composable
fun PanelContent(state: PanelUi) {
    val c = Hearth.colors
    val block = remember(state.panel?.ui) { state.panel?.ui?.let { Ui18.parse("", it.toString()) } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(state.title, style = HearthType.title, color = c.text, modifier = Modifier.padding(start = 8.dp))
        Box(Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
            when {
                state.error != null -> Text(state.error, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 8.dp))
                state.loading -> {
                    // No "Loading…": the thin line shows after 400 ms, as on every list.
                    var late by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) { kotlinx.coroutines.delay(400); late = true }
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)) { dev.dickey.hearth.ui.components.LoadLine(late) }
                }
                block != null -> UiView(block)
                else -> Text(state.panel?.text.orEmpty().ifBlank { "Nothing to show yet" }, style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 8.dp))
            }
        }
    }
}
