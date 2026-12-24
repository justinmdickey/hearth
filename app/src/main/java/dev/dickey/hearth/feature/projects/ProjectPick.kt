package dev.dickey.hearth.feature.projects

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.GroupPick
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.buttonLine
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** Over the message box of an empty new chat: the project it will be in ([name] null = none). Tap to change it. Small to look at, 48 dp to the finger. */
@Composable
fun ProjectPickChip(name: String?, onClick: () -> Unit) {
    val c = Hearth.colors
    val shape = RoundedCornerShape(18.dp)
    Box(Modifier.padding(horizontal = GROUP_SIDE).heightIn(min = 48.dp).clip(shape).clickable(role = Role.Button, onClickLabel = "Choose a project", onClick = onClick), contentAlignment = Alignment.CenterStart) {
        Row(Modifier.heightIn(min = 36.dp).clip(shape).background(c.surface).buttonLine(shape).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HIcon(HIcons.Folder, null, c.textMuted, size = 16.dp)
            Text(name ?: ProjectLogic.NO_PROJECT, style = HearthType.caption, color = if (name != null) c.text else c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun ProjectPickSheet(projects: List<Project>, current: String?, onPick: (String?) -> Unit, onDismiss: () -> Unit) = HSheet(onDismiss) { ProjectPickContent(projects, current) { onDismiss(); onPick(it) } }

/** "No project", then [projects] as they are given. */
@Composable
fun ProjectPickContent(projects: List<Project>, current: String?, onPick: (String?) -> Unit) = Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = GROUP_SIDE).padding(bottom = 24.dp)) {
    Group {
        GroupPick(ProjectLogic.NO_PROJECT, current == null, { onPick(null) })
        projects.forEach { p -> GroupPick(p.name, p.id == current, { onPick(p.id) }) }
    }
}
