package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.projects.Caption
import dev.dickey.hearth.feature.projects.ProjectCard
import dev.dickey.hearth.ui.components.FoldMark
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/**
 * What the next model was given when the chat changed engine. It waits open until the next message carries the summary;
 * after that it is one line that opens again to read.
 */
@Composable
fun HandoffCard(ui: HandoffUi, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    val sent = ui.foot == null
    var open by rememberSaveable(ui.id) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // One left edge with "Earlier" above it.
        NoteLine(ui.line, Modifier.padding(horizontal = 16.dp))
        if (sent) Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = if (open) "Hide what was handed over" else "Show what was handed over") { open = !open }
                .clearAndSetSemantics { contentDescription = ui.folded; stateDescription = if (open) "Open" else "Closed" }.padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(ui.folded, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.weight(1f))
            FoldMark(open)
        }
        if (!sent || open) ProjectCard(Modifier.clearAndSetSemantics { contentDescription = ui.spoken }) {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Caption(ui.caption)
                Text(ui.first, style = HearthType.body, color = c.text)
                ui.carried.forEach { Mark("\u2713", it, c.success, c.text) }
                ui.notCarried.forEach { Mark("\u2013", it, c.textMuted, c.textSecondary) }
                ui.foot?.let { Text(it, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(top = 2.dp)) }
            }
        }
    }
}

@Composable
private fun Mark(sign: String, text: String, signColor: androidx.compose.ui.graphics.Color, color: androidx.compose.ui.graphics.Color) {
    Row(Modifier.fillMaxWidth()) {
        Text(sign, style = HearthType.body, color = signColor, modifier = Modifier.width(22.dp))
        Text(text, style = HearthType.body, color = color, modifier = Modifier.weight(1f))
    }
}
