package dev.dickey.hearth.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** Where a group ends at the sides of a page or sheet. */
val GROUP_SIDE = 12.dp
private val RADIUS = 14.dp

/** The label over a group. */
@Composable
fun GroupLabel(text: String, modifier: Modifier = Modifier) =
    Text(text.uppercase(), style = HearthType.settingsLabel, color = Hearth.colors.textMuted, modifier = modifier.padding(start = GROUP_SIDE + 16.dp, end = GROUP_SIDE + 16.dp, top = 24.dp, bottom = 4.dp))

/**
 * One row of a group in a lazy list, which draws its rows one by one: the group's fill, its line around the outside (round where the
 * group starts and ends), and a [line] over it: every row has one but the first.
 */
@Composable
fun Modifier.groupPart(first: Boolean, last: Boolean, line: Boolean = !first): Modifier {
    val c = Hearth.colors
    val shape = remember(first, last) { RoundedCornerShape(topStart = if (first) RADIUS else 0.dp, topEnd = if (first) RADIUS else 0.dp, bottomStart = if (last) RADIUS else 0.dp, bottomEnd = if (last) RADIUS else 0.dp) }
    return clip(shape).background(c.surface).drawWithContent {
        drawContent()
        val w = 1.dp.toPx(); val r = RADIUS.toPx()
        // The outline runs on past an end that is not the group's, and is cut there.
        val top = if (first) w / 2 else -2 * r
        val bottom = if (last) size.height - w / 2 else size.height + 2 * r
        drawRoundRect(c.hairline, Offset(w / 2, top), Size(size.width - w, bottom - top), CornerRadius(r - w / 2), Stroke(w))
        if (line) drawLine(c.hairline, Offset(0f, w / 2), Offset(size.width, w / 2), w)
    }
}

/** [groupPart] for row [i] of [n], in from the sides of the page. */
@Composable
fun Modifier.groupRow(i: Int, n: Int): Modifier = padding(horizontal = GROUP_SIDE).groupPart(i == 0, i == n - 1)

/** Rows that belong together, one step lighter than what they lie on, with a line around them and between each two. What takes no room gets no line. */
@Composable
fun Group(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val c = Hearth.colors
    var lines by remember { mutableStateOf(emptyList<Int>()) }
    Layout(content, modifier.groupPart(first = true, last = true).drawWithContent {
        drawContent()
        val w = 1.dp.toPx()
        lines.forEach { y -> drawLine(c.hairline, Offset(0f, y + w / 2), Offset(size.width, y + w / 2), w) }
    }) { measurables, limits ->
        val rows = measurables.map { it.measure(limits.copy(minHeight = 0, maxHeight = androidx.compose.ui.unit.Constraints.Infinity)) }
        var y = 0
        val at = ArrayList<Int>()
        for (r in rows) { if (r.height > 0 && y > 0) at += y; y += r.height }
        layout(rows.maxOfOrNull { it.width } ?: limits.minWidth, y.coerceAtLeast(limits.minHeight)) {
            var top = 0
            for (r in rows) { r.placeRelative(0, top); top += r.height }
            if (lines != at) lines = at
        }
    }
}

/** What lies in a group and is set apart from it: a tile, a text that runs. */
@Composable
fun Modifier.block(radius: Int = 10): Modifier = clip(RoundedCornerShape(radius.dp)).background(Hearth.colors.block)

/** The line around a button that is not the one filled button: it can be seen on the page, a group and a sheet. */
@Composable
fun Modifier.buttonLine(shape: RoundedCornerShape): Modifier = border(BorderStroke(1.dp, Hearth.colors.buttonLine), shape)

/**
 * A tap on a row: the row takes the color of a track while a finger is on it. Every row that can be tapped uses this, so they all answer alike.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun Modifier.rowTap(onClick: () -> Unit, onLongClick: (() -> Unit)? = null, onLongClickLabel: String? = null, onClickLabel: String? = null, enabled: Boolean = true, role: Role? = Role.Button): Modifier {
    val source = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    return rowPress(source).combinedClickable(source, androidx.compose.foundation.LocalIndication.current, enabled = enabled, role = role, onClickLabel = onClickLabel, onLongClick = onLongClick, onLongClickLabel = onLongClickLabel, onClick = onClick)
}

/** The color of a pressed row, for a row with a tap of its own on [source]. */
@Composable
fun Modifier.rowPress(source: androidx.compose.foundation.interaction.InteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    return if (pressed) background(Hearth.colors.track) else this
}

/** The mark of a row that opens something. */
@Composable
fun Chevron() = HIcon(HIcons.Chevron, null, Hearth.colors.textMuted, size = 20.dp)

/** The mark of a row that unfolds what stands under it. */
@Composable
fun FoldMark(open: Boolean) = HIcon(if (open) HIcons.ChevronDown else HIcons.Chevron, null, Hearth.colors.textMuted, size = 20.dp)

/** One line that unfolds what stands under it: a word for what that is, and the mark. The whole row is the target. */
@Composable
fun FoldLine(text: String, open: Boolean, modifier: Modifier = Modifier, onToggle: () -> Unit) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onToggle).semantics { stateDescription = if (open) "Open" else "Closed" }.padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, style = HearthType.caption, color = Hearth.colors.textSecondary, modifier = Modifier.weight(1f))
        FoldMark(open)
    }
}

/** How wide the longest word of [text] is: a title gets at least that, so it is not broken inside a word. */
@Composable
private fun longestWord(text: String, style: TextStyle): Int {
    val measurer = androidx.compose.ui.text.rememberTextMeasurer(1)
    return remember(text, style, measurer) { kotlin.math.ceil(measurer.measure(text, style).multiParagraph.intrinsics.minIntrinsicWidth).toInt() }
}

/** Takes what [word] and [after] leave of the room, and 80 dp at the least. */
private fun Modifier.leaves(word: Int, after: androidx.compose.ui.unit.Dp): Modifier = layout { m, limits ->
    val p = m.measure(if (limits.hasBoundedWidth) limits.copy(minWidth = 0, maxWidth = (limits.maxWidth - word - after.roundToPx()).coerceAtLeast(80.dp.roundToPx()).coerceAtMost(limits.maxWidth)) else limits)
    layout(p.width, p.height) { p.placeRelative(0, 0) }
}

/**
 * The row of a group: a title, a second line, what it is now at the right, and the mark that says a tap opens it. A row without
 * [onClick] says something and opens nothing, so it has no mark. [leading] is a tile or a dot, [trailing] stands before the mark.
 */
@Composable
fun GroupRow(
    title: String, modifier: Modifier = Modifier, second: String? = null, value: String? = null,
    onClick: (() -> Unit)? = null, onLongClick: (() -> Unit)? = null, onLongClickLabel: String? = null, onClickLabel: String? = null, enabled: Boolean = true,
    chevron: Boolean = onClick != null, titleLines: Int = 2, secondLines: Int = 1, valueLines: Int = 1, secondOverflow: TextOverflow = TextOverflow.Ellipsis,
    titleColor: Color? = null, secondColor: Color? = null, valueColor: Color? = null, titleStyle: TextStyle = HearthType.rowTitle,
    leading: (@Composable () -> Unit)? = null, secondLeading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null,
    /** More lines under the second one. */
    under: (@Composable () -> Unit)? = null, role: Role = Role.Button,
) {
    val c = Hearth.colors
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).then(if (onClick != null) Modifier.rowTap(onClick, onLongClick, onLongClickLabel, onClickLabel, enabled, role) else Modifier.semantics(mergeDescendants = true) {})
            .alpha(if (enabled) 1f else 0.5f).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) { leading(); Spacer(Modifier.width(12.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, style = titleStyle, color = titleColor ?: c.text, maxLines = titleLines, overflow = TextOverflow.Ellipsis)
            if (second != null) Row {
                if (secondLeading != null) {
                    // Beside the first line, however many there are.
                    Box(Modifier.height(with(LocalDensity.current) { HearthType.body.lineHeight.toDp() }), contentAlignment = Alignment.Center) { secondLeading() }; Spacer(Modifier.width(6.dp))
                }
                Text(second, style = HearthType.body, color = secondColor ?: c.textSecondary, maxLines = secondLines, overflow = secondOverflow)
            }
            under?.invoke()
        }
        if (value != null) { Spacer(Modifier.width(12.dp)); val word = longestWord(title, titleStyle); Text(value, style = HearthType.body, color = valueColor ?: c.textSecondary, maxLines = valueLines, textAlign = TextAlign.End, overflow = TextOverflow.Ellipsis, modifier = Modifier.leaves(word, if (chevron) 24.dp else 0.dp).widthIn(max = if (valueLines > 1) 200.dp else 160.dp)) }
        if (trailing != null) { Spacer(Modifier.width(12.dp)); trailing() }
        if (chevron) { Spacer(Modifier.width(4.dp)); Chevron() }
    }
}

/** A row that opens a page and has a switch of its own at the right: two targets, a line between them. */
@Composable
fun GroupSwitchRow(
    title: String, on: Boolean, onToggle: (Boolean) -> Unit, modifier: Modifier = Modifier, second: String? = null, onOpen: (() -> Unit)? = null, enabled: Boolean = true,
    secondLines: Int = 1, titleLines: Int = 2, titleColor: Color? = null, secondColor: Color? = null, switchLabel: String = title,
    leading: (@Composable () -> Unit)? = null, secondLeading: (@Composable () -> Unit)? = null, switchModifier: Modifier = Modifier,
    /** What TalkBack says for the row, when the words on it are not enough. */
    spoken: String? = null,
    /** More lines under the second one. */
    under: (@Composable () -> Unit)? = null,
) {
    val c = Hearth.colors
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
        GroupRow(title, Modifier.weight(1f).then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier), second = second, onClick = onOpen, chevron = false, titleLines = titleLines, secondLines = secondLines, titleColor = titleColor, secondColor = secondColor, leading = leading, secondLeading = secondLeading, under = under)
        if (onOpen != null) Box(Modifier.width(1.dp).height(28.dp).background(c.buttonLine))
        Box(
            switchModifier.fillMaxHeight().heightIn(min = 48.dp).toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onToggle).semantics { contentDescription = switchLabel }.padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center,
        ) { HSwitch(on, enabled) }
    }
}

/** One of several, in a group: the one in use has a tint and a check. */
@Composable
fun GroupPick(title: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, second: String? = null, enabled: Boolean = true, secondLines: Int = 1, secondColor: Color? = null, titleColor: Color? = null, onClickLabel: String? = null, leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null, under: (@Composable () -> Unit)? = null) {
    val c = Hearth.colors
    GroupRow(
        title, modifier.background(if (selected) c.accentMuted else Color.Transparent).semantics { this.selected = selected }, second = second, onClick = onClick, enabled = enabled, chevron = false,
        secondLines = secondLines, secondColor = secondColor, titleColor = titleColor, onClickLabel = onClickLabel, leading = leading, under = under, role = Role.RadioButton,
        trailing = if (trailing == null && !selected) null else ({ Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { trailing?.invoke(); if (selected) HIcon(HIcons.Check, null, c.accentText, size = 20.dp) } }),
    )
}

/** The field that searches a list: outlined, like every field. */
@Composable
fun SearchBox(text: String, onText: (String) -> Unit, label: String, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    val shape = RoundedCornerShape(10.dp)
    BasicTextField(
        text, onText, singleLine = true, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText),
        keyboardOptions = dev.dickey.hearth.ui.components.HKeyboard.text(),
        modifier = modifier.fillMaxWidth().semantics { contentDescription = label },
        decorationBox = { inner ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape).background(c.surface).buttonLine(shape).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                HIcon(HIcons.Search, null, c.textMuted, size = 18.dp)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { if (text.isEmpty()) Text(label, style = HearthType.rowTitle, color = c.textMuted); inner() }
            }
        },
    )
}

/** One of a few, side by side: 36 dp drawn in a target of 48. The one in use is tinted, the others have a line around them. */
@Composable
fun PickChip(label: String, on: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, role: Role = Role.RadioButton) {
    val c = Hearth.colors
    val shape = RoundedCornerShape(18.dp)
    Box(modifier.heightIn(min = 48.dp).selectable(on, enabled = enabled, role = role, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.heightIn(min = 36.dp).clip(shape).then(if (on) Modifier.background(c.accentMuted) else Modifier.background(c.surface).buttonLine(shape)).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
            Text(label, style = HearthType.label, color = if (on) c.accentText else if (enabled) c.textSecondary else c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
