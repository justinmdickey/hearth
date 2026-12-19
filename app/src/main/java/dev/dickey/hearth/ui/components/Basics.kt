package dev.dickey.hearth.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** One row of the small menu at the top left of a tab's header. */
data class HeaderMenuItem(val label: String, val onClick: () -> Unit)

/** The ⋯ menu every tab header carries (Files lives in it). Set only around the four tab pages; null elsewhere. */
val LocalHeaderMenu = androidx.compose.runtime.compositionLocalOf<List<HeaderMenuItem>?> { null }

data class HeaderAction(val icon: ImageVector, val description: String, val tint: Color? = null, val onClick: () -> Unit)

/** 48 dp row: optional back, title, optional live dot, at most two actions. */
@Composable
fun AppHeader(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    live: Boolean = false,
    actions: List<HeaderAction> = emptyList(),
    /** Replaces the title (the search field); the buttons around it stay where they are. */
    titleContent: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = null,
) {
    val c = Hearth.colors
    val menu = LocalHeaderMenu.current
    var menuOpen by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Row(modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconTap(HIcons.Back, "Back", c.text, onBack)
        else if (menu != null) Box {
            IconTap(HIcons.More, "Menu", c.textSecondary, { menuOpen = true })
            androidx.compose.material3.DropdownMenu(menuOpen, { menuOpen = false }, containerColor = c.raised, shape = RoundedCornerShape(12.dp)) {
                menu.forEach { m ->
                    androidx.compose.material3.DropdownMenuItem(text = { Text(m.label, style = HearthType.rowTitle, color = c.text) }, onClick = { menuOpen = false; m.onClick() }, modifier = Modifier.widthIn(min = 160.dp).heightIn(min = 48.dp))
                }
            }
        }
        else Spacer(Modifier.width(16.dp))
        if (titleContent != null) Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) { titleContent() }
        else Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = HearthType.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (live) RunDot()
        }
        actions.forEach { IconTap(it.icon, it.description, it.tint ?: c.textSecondary, it.onClick) }
        if (actions.isEmpty()) Spacer(Modifier.width(8.dp))
    }
}

@Composable
fun IconTap(icon: ImageVector, description: String, tint: Color, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        HIcon(icon, description, tint)
    }
}

/** 8 dp pulsing dot: the only "still working" signal. Still under reduced motion is handled by the system animator scale. */
@Composable
fun RunDot(modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "run")
    val a by t.animateFloat(1f, 0.35f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "pulse")
    Box(modifier.size(8.dp).alpha(a).background(Hearth.colors.accentText, CircleShape))
}

@Composable
fun Dot(color: Color, modifier: Modifier = Modifier, size: Int = 8) {
    Box(modifier.size(size.dp).background(color, CircleShape))
}

/** Two-line list row. Whole row is one tap target. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ListRow(
    title: String,
    modifier: Modifier = Modifier,
    second: AnnotatedString? = null,
    secondColor: Color? = null,
    secondLeading: (@Composable () -> Unit)? = null,
    titleColor: Color? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val c = Hearth.colors
    val click = if (onClick != null) Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick) else Modifier
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).then(click).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(title, style = HearthType.rowTitle, color = titleColor ?: c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (second != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    secondLeading?.invoke()
                    Text(second, style = HearthType.body, color = secondColor ?: c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (trailing != null) { Spacer(Modifier.width(12.dp)); trailing() }
    }
}

/** Pill button: accent fill, 34 dp drawn in a 48 dp target. */
@Composable
fun PillButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val c = Hearth.colors
    Box(modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.height(34.dp).clip(RoundedCornerShape(17.dp))
                .background(if (enabled) c.accent else c.track)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center,
        ) { Text(label, style = HearthType.label, color = if (enabled) c.onAccent else c.textSecondary) }
    }
}

/** Text action: accent for the action, secondary for the way out, error for a destructive confirm. */
@Composable
fun TextAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, color: Color? = null, enabled: Boolean = true) {
    val c = Hearth.colors
    Box(modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        Text(label, style = HearthType.label, color = if (enabled) (color ?: c.accentText) else c.textMuted)
    }
}

/** Empty or failed page: one line, one optional action. */
@Composable
fun StateBlock(line: String, modifier: Modifier = Modifier, action: String? = null, onAction: (() -> Unit)? = null) {
    val c = Hearth.colors
    Column(modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(line, style = HearthType.title, color = c.textSecondary, textAlign = TextAlign.Center)
        if (action != null && onAction != null) { Spacer(Modifier.height(8.dp)); TextAction(action, onAction) }
    }
}

/** Thin accent line under the header while content is loading (after 400 ms the caller shows it). */
@Composable
fun LoadLine(visible: Boolean) {
    val c = Hearth.colors
    Box(Modifier.fillMaxWidth().height(2.dp).background(if (visible) c.accentText else Color.Transparent))
}

/** One caption line under the header: "Reconnecting…" or "Offline", with a warning dot. */
@Composable
fun ConnectionLine(text: String?, modifier: Modifier = Modifier) {
    if (text == null) return
    val c = Hearth.colors
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Dot(c.warning)
        Text(text, style = HearthType.caption, color = c.textSecondary)
    }
}
