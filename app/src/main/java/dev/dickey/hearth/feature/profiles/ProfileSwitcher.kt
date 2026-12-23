package dev.dickey.hearth.feature.profiles

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

data class ProfileItem(val id: String, val name: String, val accent: Color, val topics: Int, val icon: String = "")

/** What the Chat bar needs to show the profile and switch it. */
class ProfileUi(
    val active: ProfileItem, val items: List<ProfileItem>,
    val onSwitch: (String) -> Unit = {}, val onManage: () -> Unit = {},
    /** Other profiles whose Inbox needs the person: a dot beside them, never a number or a title. */
    val needs: Set<String> = emptySet(),
)

/** A round tag: the profile's icon (home, briefcase, server) or, without one, its first letter, on its accent. */
@Composable
fun ProfileAvatar(name: String, accent: Color, size: Int = 28, icon: String = "") {
    val c = Hearth.colors
    val tone = accent.copy(alpha = 1f).let { if (c.background.red > 0.5f) c.text else it }
    val glyph = when (icon) { "home" -> dev.dickey.hearth.ui.components.HIcons.Home; "briefcase" -> dev.dickey.hearth.ui.components.HIcons.Briefcase; "server" -> dev.dickey.hearth.ui.components.HIcons.Server; else -> null }
    Box(Modifier.size(size.dp).clip(CircleShape).background(accent.copy(alpha = 0.22f)), contentAlignment = Alignment.Center) {
        if (glyph != null) dev.dickey.hearth.ui.components.HIcon(glyph, null, tone, size = (size * 0.6f).dp)
        else Text(name.trim().firstOrNull()?.uppercase() ?: "?", style = HearthType.label, color = tone)
    }
}

/** Under the chat title: the profile this chat is in, in its colour. Tap opens the switcher. */
@Composable
fun ProfileChip(p: ProfileUi, onClick: () -> Unit) {
    val c = Hearth.colors
    val tone = p.active.accent.copy(alpha = 1f).let { if (c.background.red > 0.5f) c.text else it }
    Row(
        Modifier.heightIn(min = 28.dp).clip(RoundedCornerShape(14.dp)).background(p.active.accent.copy(alpha = 0.18f))
            .clickable(role = Role.Button, onClickLabel = "Switch profile", onClick = onClick).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ProfileAvatar(p.active.name, p.active.accent, 16, p.active.icon)
        Text(p.active.name, style = HearthType.caption, color = tone, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The title of the Chat bar: avatar, name and a chevron. Tap opens the switcher. */
@Composable
fun ProfileTitle(p: ProfileUi, live: Boolean, onClick: () -> Unit) {
    val c = Hearth.colors
    Row(
        Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).clickable(role = Role.Button, onClickLabel = "Switch profile", onClick = onClick).padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ProfileAvatar(p.active.name, p.active.accent, 28, p.active.icon)
        Text(p.active.name, style = HearthType.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        Text("▾", style = HearthType.body, color = c.textMuted)
        // Another profile needs you: a dot, nothing of what or how much.
        if (p.needs.any { it != p.active.id }) dev.dickey.hearth.ui.components.Dot(c.warning, Modifier.testTag("profile-needs").semantics { contentDescription = "Another profile needs you" }, size = 7)
        if (live) dev.dickey.hearth.ui.components.RunDot()
    }
}

/** The profiles and "Manage". Switching swaps the whole chat. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileSheet(p: ProfileUi, onDismiss: () -> Unit) {
    val c = Hearth.colors
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = c.background) { ProfileSheetContent(p, onDismiss) }
}

@Composable
fun ProfileSheetContent(p: ProfileUi, onDismiss: () -> Unit) {
    val c = Hearth.colors
    run {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            p.items.forEach { it ->
                val on = it.id == p.active.id
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(14.dp)).background(if (on) c.accentMuted else c.surface)
                        .clickable(role = Role.Button, onClickLabel = "Switch to ${it.name}") { onDismiss(); if (!on) p.onSwitch(it.id) }.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ProfileAvatar(it.name, it.accent, 36, it.icon)
                    Column(Modifier.weight(1f)) {
                        Text(it.name, style = HearthType.rowTitle.copy(fontWeight = FontWeight.Medium), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (it.topics == 1) "1 topic" else "${it.topics} topics", style = HearthType.caption, color = c.textSecondary)
                    }
                    if (!on && it.id in p.needs) dev.dickey.hearth.ui.components.Dot(c.warning, Modifier.testTag("needs-" + it.id).semantics { contentDescription = "Needs you" })
                    if (on) Text("✓", style = HearthType.rowTitle, color = c.accentText)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { TextAction("Manage", { onDismiss(); p.onManage() }) }
        }
    }
}
