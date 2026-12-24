package dev.dickey.hearth.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** Section label above a card. */
@Composable
fun SettingsSection(label: String?, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val c = Hearth.colors
    Column(modifier.fillMaxWidth()) {
        if (label != null) Text(label.uppercase(), style = HearthType.settingsLabel, color = c.textMuted, modifier = Modifier.padding(start = 28.dp, top = 24.dp, bottom = 4.dp))
        else Spacer(Modifier.size(12.dp))
        Column(Modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface)) { content() }
    }
}

@Composable
private fun RowShell(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val click = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp).then(click).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) { content() }
}

@Composable
private fun TitleBlock(title: String, second: String?, titleColor: Color, secondColor: Color, modifier: Modifier = Modifier, medium: Boolean = false, titleLines: Int = 1, secondLines: Int = 1) {
    Column(modifier) {
        Text(title, style = if (medium) HearthType.rowTitle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium) else HearthType.rowTitle, color = titleColor, maxLines = titleLines, overflow = TextOverflow.Ellipsis)
        if (second != null) Text(second, style = HearthType.body, color = secondColor, maxLines = secondLines, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun ToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true, second: String? = null, secondLines: Int = 1) {
    val c = Hearth.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TitleBlock(title, second, if (enabled) c.text else c.textMuted, c.textSecondary, Modifier.weight(1f).padding(end = if (secondLines > 1) 12.dp else 0.dp), secondLines = secondLines)
        HSwitch(checked, enabled)
    }
}

@Composable
fun HSwitch(checked: Boolean, enabled: Boolean = true) {
    val c = Hearth.colors
    Switch(
        checked = checked, onCheckedChange = null, enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedTrackColor = c.accent, checkedThumbColor = c.onAccent, checkedBorderColor = Color.Transparent,
            uncheckedTrackColor = c.track, uncheckedThumbColor = c.textSecondary, uncheckedBorderColor = Color.Transparent,
            disabledCheckedTrackColor = c.track, disabledUncheckedTrackColor = c.track,
            disabledCheckedThumbColor = c.textMuted, disabledUncheckedThumbColor = c.textMuted,
            disabledCheckedBorderColor = Color.Transparent, disabledUncheckedBorderColor = Color.Transparent,
        ),
    )
}

@Composable
fun ChoiceRow(title: String, value: String, onClick: () -> Unit) = ValueRow(title, value, onClick, chevron = true)

/** Text row: title, value on the right, chevron. */
@Composable
fun TextRow(title: String, value: String, onClick: () -> Unit) = ValueRow(title, value, onClick, chevron = true)

@Composable
fun OpenRow(title: String, value: String? = null, second: String? = null, onClick: () -> Unit) = ValueRow(title, value, onClick, chevron = true, second = second)

@Composable
private fun ValueRow(title: String, value: String?, onClick: (() -> Unit)?, chevron: Boolean, second: String? = null) {
    val c = Hearth.colors
    RowShell(onClick = onClick) {
        TitleBlock(title, second, c.text, c.textSecondary, Modifier.weight(1f), titleLines = 2)
        if (value != null) {
            Spacer(Modifier.width(12.dp))
            Text(value, style = HearthType.body, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp))
        }
        if (chevron) { Spacer(Modifier.width(4.dp)); HIcon(HIcons.Chevron, null, c.textMuted, size = 20.dp) }
    }
}

@Composable
fun InfoRow(title: String, value: String) {
    val c = Hearth.colors
    RowShell {
        Text(title, style = HearthType.rowTitle, color = c.textSecondary, modifier = Modifier.weight(1f), maxLines = 1)
        Text(value, style = HearthType.body, color = c.text, maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.End, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 220.dp))
    }
}

@Composable
fun ActionRow(title: String, onClick: () -> Unit, second: String? = null, destructive: Boolean = false, secondIsError: Boolean = false) {
    val c = Hearth.colors
    RowShell(onClick = onClick) {
        TitleBlock(title, second, if (destructive) c.error else c.accentText, if (secondIsError) c.error else c.textSecondary, Modifier.weight(1f), medium = true)
    }
}

/** Server row: name, host, status dot, chevron. status: true connected, false can't connect, null not set. */
@Composable
fun ServerRow(name: String, host: String, status: Boolean?, onClick: () -> Unit) {
    val c = Hearth.colors
    RowShell(onClick = onClick) {
        TitleBlock(name, host, c.text, c.textSecondary, Modifier.weight(1f))
        StatusDot(status)
        Spacer(Modifier.width(8.dp)); HIcon(HIcons.Chevron, null, c.textMuted, size = 20.dp)
    }
}

@Composable
fun StatusDot(status: Boolean?) {
    val c = Hearth.colors
    when (status) {
        true -> Dot(c.success)
        false -> Dot(c.error)
        null -> Box(Modifier.size(8.dp).border(1.5.dp, c.track, CircleShape))
    }
}

@Composable
fun AccentRow(selected: AccentChoice, onPick: (AccentChoice) -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("Accent", style = HearthType.rowTitle, color = c.text, modifier = Modifier.heightIn(min = 40.dp).padding(top = 8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            AccentChoice.entries.forEach { a ->
                Box(
                    Modifier.size(40.dp).clip(CircleShape).selectable(a == selected, role = Role.RadioButton) { onPick(a) },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(if (a == selected) 40.dp else 30.dp)
                            .then(if (a == selected) Modifier.border(2.dp, c.text, CircleShape) else Modifier)
                            .padding(if (a == selected) 5.dp else 0.dp).background(Color(a.value), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) { if (a == selected) HIcon(HIcons.Check, "Selected", c.onAccent, size = 20.dp) }
                }
            }
        }
    }
}

// ---- Dialogs ----

@Composable
fun HDialog(title: String, onDismiss: () -> Unit, confirm: @Composable () -> Unit, text: String? = null, body: (@Composable () -> Unit)? = null, dismissLabel: String = "Cancel") {
    val c = Hearth.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.raised,
        shape = RoundedCornerShape(12.dp),
        title = { Text(title, style = HearthType.sectionTitle, color = c.text) },
        text = if (text != null || body != null) ({
            Column { if (text != null) Text(text, style = HearthType.body, color = c.textSecondary); body?.invoke() }
        }) else null,
        confirmButton = confirm,
        dismissButton = { TextAction(dismissLabel, onDismiss, color = c.textSecondary) },
    )
}

@Composable
fun <T> PickerDialog(title: String, options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit, onDismiss: () -> Unit) {
    val c = Hearth.colors
    HDialog(title, onDismiss, confirm = {}, body = {
        // Bounded and lazy: a long list (hundreds of models) scrolls inside the dialog instead of being clipped.
        androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp).semantics { contentDescription = "Options" }) {
            items(options.size) { i ->
                val (v, label) = options[i]
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(v == selected, role = Role.RadioButton) { onPick(v); onDismiss() },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(v == selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = c.accentText, unselectedColor = c.textSecondary))
                    Spacer(Modifier.width(12.dp)); Text(label, style = HearthType.rowTitle, color = c.text, modifier = Modifier.weight(1f))
                }
            }
        }
    })
}

@Composable
fun HField(
    value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier,
    placeholder: String? = null, secret: Boolean = false, singleLine: Boolean = true, minLines: Int = 1,
    /** The field holds something that was refused: outlined in the error color. */
    wrong: Boolean = false, enabled: Boolean = true,
) {
    val c = Hearth.colors
    OutlinedTextField(
        value = value, onValueChange = onChange, modifier = modifier.fillMaxWidth(), isError = wrong, enabled = enabled,
        label = { Text(label, style = HearthType.body) },
        placeholder = placeholder?.let { { Text(it, style = HearthType.rowTitle, color = c.textMuted) } },
        singleLine = singleLine, minLines = minLines, shape = RoundedCornerShape(10.dp),
        textStyle = HearthType.rowTitle.copy(color = c.text),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = c.surface, unfocusedContainerColor = c.surface, disabledContainerColor = c.surface,
            focusedIndicatorColor = c.accentText, unfocusedIndicatorColor = c.track,
            focusedLabelColor = c.accentText, unfocusedLabelColor = c.textMuted,
            cursorColor = c.accentText, focusedTextColor = c.text, unfocusedTextColor = c.text,
            errorContainerColor = c.surface, errorIndicatorColor = c.error, errorLabelColor = c.error, errorCursorColor = c.accentText, errorTextColor = c.text,
            disabledTextColor = c.textSecondary, disabledIndicatorColor = c.track, disabledLabelColor = c.textMuted,
        ),
    )
}

/** One-field dialog: Save, Cancel, optional Remove. */
@Composable
fun EditDialog(title: String, initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit, onRemove: (() -> Unit)? = null, secret: Boolean = false, singleLine: Boolean = true, placeholder: String? = null) {
    val c = Hearth.colors
    var v = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(initial) }
    HDialog(
        title, onDismiss,
        confirm = {
            Row {
                if (onRemove != null) TextAction("Remove", { onRemove(); onDismiss() }, color = c.error)
                TextAction("Save", { onSave(v.value.trim()); onDismiss() })
            }
        },
        body = { HField(v.value, { v.value = it }, title, Modifier.padding(top = 12.dp), placeholder = placeholder, secret = secret, singleLine = singleLine, minLines = if (singleLine) 1 else 3) },
    )
}

@Composable
fun ConfirmDialog(question: String, consequence: String, verb: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val c = Hearth.colors
    HDialog(question, onDismiss, text = consequence, confirm = { TextAction(verb, { onConfirm(); onDismiss() }, color = c.error) })
}
