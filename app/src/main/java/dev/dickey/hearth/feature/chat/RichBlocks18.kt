package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import dev.dickey.hearth.feature.chat.FindText as M3Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.net.DeviceControl
import dev.dickey.hearth.net.DeviceException
import dev.dickey.hearth.net.DeviceState
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.PickChip
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.components.buttonLine
import dev.dickey.hearth.ui.components.groupPart
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ---------- shared ----------

@Composable
internal fun B18Plate(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Hearth.colors.surface)) { content() }
}

@Composable
internal fun T(text: String, style: androidx.compose.ui.text.TextStyle = HearthType.body, color: Color = Hearth.colors.text, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE, align: TextAlign? = null) =
    M3Text(text, style = style, color = color, modifier = modifier, maxLines = maxLines, overflow = TextOverflow.Ellipsis, textAlign = align)

/** "<entry>:<n>" once the server has stored the message; the list key until then. */
@Composable
internal fun blockId(index: Int): String { val m = LocalMsg.current; return (m.entryId ?: m.key) + ":" + index }

// ---------- choices ----------

@Composable
fun ChoicesView(b: ChoicesBlock) {
    val c = Hearth.colors; val env = LocalReplyEnv.current; val msg = LocalMsg.current
    val state = Blocks18.choiceState(b.options, env.userAfter(msg.key).firstOrNull())
    val live = state is Blocks18.ChoiceState.Live && !msg.streaming && !env.readOnly
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        b.question?.let { T(it, HearthType.rowTitle) }
        b.options.forEachIndexed { i, o ->
            val picked = state is Blocks18.ChoiceState.Picked && state.index == i
            val dim = state !is Blocks18.ChoiceState.Live && !picked
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(if (picked) c.accentMuted else c.surface).buttonLine(RoundedCornerShape(14.dp)).alpha(if (dim) 0.4f else 1f)
                    .clickable(enabled = live, role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Choose $o") { env.send(o) }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                T(o, HearthType.rowTitle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), c.text, Modifier.weight(1f))
                if (picked) HIcon(HIcons.Check, "Chosen", c.accentText, size = 20.dp)
            }
        }
    }
}

// ---------- form ----------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FormView(b: FormBlock, idOverride: String? = null) {
    val c = Hearth.colors; val env = LocalReplyEnv.current; val msg = LocalMsg.current
    val id = idOverride ?: blockId(b.index)
    val answer = env.userAfter(msg.key).firstNotNullOfOrNull { t -> Blocks18.splitFormAnswer(t)?.takeIf { it.second == id }?.let { t } }
    val locked = answer != null
    val values = remember(id) {
        mutableStateMapOf<String, String>().also { m ->
            m.putAll(Blocks18.initialValues(b))
            env.blocks.get("form:$id")?.let { saved -> saved.split('\u0001').forEach { kv -> val k = kv.substringBefore('\u0002'); if (k in m) m[k] = kv.substringAfter('\u0002', "") } }
        }
    }
    val shown: Map<String, String> = if (locked) Blocks18.answerValues(b, answer!!) ?: values else values
    fun set(name: String, v: String) {
        if (locked) return
        values[name] = v
        env.blocks.put("form:$id", values.entries.joinToString("\u0001") { it.key + "\u0002" + it.value })
    }
    val ok = Blocks18.canSubmit(b, shown)
    Column(Modifier.fillMaxWidth().groupPart(first = true, last = true).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        T(b.title, HearthType.title)
        b.fields.forEach { f ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                T(f.label + if (f.required) " *" else "", HearthType.caption, if (locked) c.textMuted else c.textSecondary)
                val v = shown[f.name].orEmpty()
                when (f.type) {
                    FormType.Text, FormType.Number -> FormInput(v, { set(f.name, it) }, f.placeholder ?: "", f.type == FormType.Number, !locked,
                        error = f.type == FormType.Number && v.isNotBlank() && Blocks18.numberValue(f, v) == null)
                    FormType.Date -> FormPicker(if (v.isEmpty()) "" else v, "Pick a date", !locked) { ctx ->
                        val d = runCatching { java.time.LocalDate.parse(v) }.getOrElse { java.time.LocalDate.now() }
                        android.app.DatePickerDialog(ctx, { _, y, m, day -> set(f.name, "%04d-%02d-%02d".format(y, m + 1, day)) }, d.year, d.monthValue - 1, d.dayOfMonth).show()
                    }
                    FormType.Time -> {
                        val ctx = LocalContext.current
                        val pretty = remember(v) { runCatching { java.time.LocalTime.parse(v).let { t -> if (android.text.format.DateFormat.is24HourFormat(ctx)) t.toString() else t.format(java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT)) } }.getOrDefault("") }
                        FormPicker(pretty, "Pick a time", !locked) { cx ->
                            val t = runCatching { java.time.LocalTime.parse(v) }.getOrElse { java.time.LocalTime.of(8, 0) }
                            android.app.TimePickerDialog(cx, { _, h, m -> set(f.name, "%02d:%02d".format(h, m)) }, t.hour, t.minute, android.text.format.DateFormat.is24HourFormat(cx)).show()
                        }
                    }
                    FormType.Choice -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        f.options.forEach { o -> PickChip(o, v == o, { set(f.name, if (v == o && !f.required) "" else o) }, enabled = !locked) }
                    }
                    FormType.Multi -> {
                        val chosen = Blocks18.multiOf(f, v)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            f.options.forEach { o -> PickChip(o, o in chosen, { set(f.name, f.options.filter { x -> if (x == o) o !in chosen else x in chosen }.joinToString(",")) }, enabled = !locked, role = androidx.compose.ui.semantics.Role.Checkbox) }
                        }
                    }
                    FormType.Toggle -> Switch(
                        v == "true", { set(f.name, it.toString()) }, enabled = !locked,
                        colors = SwitchDefaults.colors(checkedTrackColor = c.accent, checkedThumbColor = c.onAccent, uncheckedTrackColor = c.track, uncheckedThumbColor = c.textSecondary, uncheckedBorderColor = c.track,
                            disabledCheckedTrackColor = c.accentMuted, disabledUncheckedTrackColor = c.track, disabledCheckedThumbColor = c.textSecondary, disabledUncheckedThumbColor = c.textMuted, disabledUncheckedBorderColor = c.track),
                    )
                }
            }
        }
        if (locked) T("Sent", HearthType.caption, c.textMuted)
        else PillButton(b.submit, { env.send(Blocks18.formAnswer(b, id, values)); }, enabled = ok && !msg.streaming && !env.readOnly)
    }
}

@Composable
private fun FormInput(value: String, onChange: (String) -> Unit, placeholder: String, number: Boolean, enabled: Boolean, error: Boolean) {
    val c = Hearth.colors
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).background(c.raised).border(1.dp, if (error) c.error else c.track, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty()) T(placeholder, HearthType.rowTitle, c.textMuted)
        BasicTextField(
            value, { onChange(it.replace('\n', ' ')) }, enabled = enabled, singleLine = true, textStyle = HearthType.rowTitle.copy(color = if (enabled) c.text else c.textSecondary), cursorBrush = SolidColor(c.accentText),
            keyboardOptions = KeyboardOptions(keyboardType = if (number) KeyboardType.Decimal else KeyboardType.Text), modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun FormPicker(text: String, hint: String, enabled: Boolean, open: (android.content.Context) -> Unit) {
    val c = Hearth.colors; val ctx = LocalContext.current
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).background(c.raised).border(1.dp, c.track, RoundedCornerShape(10.dp)).clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button) { open(ctx) }.padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
        if (text.isEmpty()) T(hint, HearthType.rowTitle, c.textMuted) else T(text, HearthType.rowTitle, if (enabled) c.text else c.textSecondary)
    }
}

// ---------- map ----------

@Composable
fun MapView(b: MapBlock) {
    val c = Hearth.colors; val env = LocalReplyEnv.current
    var missing by remember { mutableStateOf(false) }
    B18Plate {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (b.kind == MapKind.Place) {
                T(b.place.orEmpty(), HearthType.title); b.address?.let { T(it, HearthType.body, c.textSecondary) }
            } else {
                T(b.from.orEmpty() + " → " + b.to.orEmpty(), HearthType.title)
                val line = listOfNotNull(b.distance, b.duration, b.mode.replaceFirstChar { it.uppercase() }).joinToString(" · ")
                T(line, HearthType.body, c.textSecondary)
            }
            b.note?.let { T(it, HearthType.body, c.textSecondary) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                PillButton("Open in Maps", { missing = !env.openMaps(Blocks18.mapUri(b)) })
                if (missing) T("No maps app found", HearthType.caption, c.warning)
            }
        }
    }
}

// ---------- weather ----------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WeatherView(b: WeatherBlock) {
    val c = Hearth.colors
    val deg = if (b.metric) "°C" else "°F"; val wind = if (b.metric) "km/h" else "mph"; val amount = if (b.metric) "mm" else "in"
    fun t(d: Double) = Blocks18.plain(d) + "°"
    fun cond(s: String) = s.replace('-', ' ').replaceFirstChar { it.uppercase() }
    B18Plate {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            T(b.place, HearthType.title)
            b.now?.let { n ->
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    T(Blocks18.plain(n.temp) + "°", HearthType.title.copy(fontSize = androidx.compose.ui.unit.TextUnit(40f, androidx.compose.ui.unit.TextUnitType.Sp), fontWeight = androidx.compose.ui.text.font.FontWeight.Bold))
                    Column {
                        T(cond(n.cond), HearthType.rowTitle)
                        val bits = listOfNotNull(n.feels?.let { "Feels ${t(it)}" }, n.wind?.let { "Wind ${Blocks18.plain(it)} $wind" }, n.humidity?.let { "Humidity ${Blocks18.plain(it)}%" })
                        if (bits.isNotEmpty()) T(bits.joinToString(" · "), HearthType.caption, c.textSecondary)
                    }
                }
            }
            b.hours.chunked(6).forEach { rowHours ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    rowHours.forEach { h ->
                        val first = h === b.hours.first()
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (first) c.accentMuted else Color.Transparent).padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            T(h.time.substringAfter('T'), HearthType.caption, if (first) c.text else c.textSecondary, maxLines = 1)
                            T(t(h.temp), HearthType.rowTitle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), c.text)
                            T(h.rain?.let { Blocks18.plain(it) + "%" } ?: " ", HearthType.caption, c.textMuted)
                        }
                    }
                    repeat(6 - rowHours.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            b.days.forEach { d ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    T(dayName(d.date), HearthType.body, modifier = Modifier.width(72.dp))
                    T(cond(d.cond), HearthType.body, c.textSecondary, Modifier.weight(1f), maxLines = 1)
                    d.amount?.let { T(Blocks18.plain(it) + " $amount", HearthType.caption, c.info) }
                    T(t(d.min) + " / " + t(d.max), HearthType.body, align = TextAlign.End, modifier = Modifier.width(88.dp))
                }
            }
        }
    }
}

private fun Modifier.widthIn96() = this.width(64.dp)
private fun dayName(date: String): String = runCatching { java.time.LocalDate.parse(date).dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault()) + " " + date.substring(8) }.getOrDefault(date)

// ---------- audio ----------

@Composable
fun AudioView(b: AudioBlock) {
    val c = Hearth.colors; val env = LocalReplyEnv.current; val scope = rememberCoroutineScope()
    val player = remember { arrayOfNulls<android.media.MediaPlayer>(1) }
    var playing by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pos by remember { mutableIntStateOf(0) }
    var len by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    var drag by remember { mutableFloatStateOf(0f) }
    DisposableEffect(Unit) { onDispose { runCatching { player[0]?.release() }; player[0] = null } }
    LaunchedEffect(playing) { while (playing) { player[0]?.let { if (!dragging) pos = runCatching { it.currentPosition }.getOrDefault(pos) }; delay(250) } }
    fun toggle() {
        val mp = player[0]
        if (mp != null) { if (playing) { mp.pause(); playing = false } else { mp.start(); playing = true }; return }
        val files = env.files; val dir = env.cacheDir
        if (files == null || dir == null) { error = "Can't play here"; return }
        loading = true; error = null
        scope.launch {
            val f = java.io.File(dir, "audio").apply { mkdirs() }.let { java.io.File(it, Integer.toHexString(b.src.hashCode()) + "." + b.src.substringAfterLast('.')) }
            val status = if (f.exists() && f.length() > 0) 200 else files.download(Blocks18.audioPath(b.src), f)
            loading = false
            if (status != 200) { f.delete(); error = when (status) { 404 -> "File not found"; 410 -> "Deleted"; else -> "Couldn't load the audio" }; return@launch }
            runCatching {
                val m = android.media.MediaPlayer(); m.setDataSource(f.absolutePath); m.prepare()
                m.setOnCompletionListener { playing = false; pos = 0; runCatching { it.seekTo(0) } }
                player[0] = m; len = m.duration; m.start(); playing = true
            }.onFailure { error = "Couldn't play this file" }
        }
    }
    fun fmt(ms: Int): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
    B18Plate {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            T(b.title, HearthType.rowTitle, modifier = Modifier.padding(start = 4.dp, top = 4.dp), maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(if (loading) c.track else c.text).clickable(enabled = !loading, role = androidx.compose.ui.semantics.Role.Button, onClickLabel = if (playing) "Pause" else "Play") { toggle() },
                    contentAlignment = Alignment.Center,
                ) { T(if (loading) "…" else if (playing) "❚❚" else "▶", HearthType.label, if (loading) c.textMuted else c.background) }
                Slider(
                    value = if (dragging) drag else if (len > 0) pos.toFloat() / len else 0f, onValueChange = { dragging = true; drag = it },
                    onValueChangeFinished = { dragging = false; player[0]?.let { m -> val to = (drag * len).toInt(); m.seekTo(to); pos = to } },
                    enabled = len > 0, modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    colors = SliderDefaults.colors(thumbColor = c.accent, activeTrackColor = c.accent, inactiveTrackColor = c.track, disabledThumbColor = c.track, disabledActiveTrackColor = c.track, disabledInactiveTrackColor = c.track),
                )
                T(if (len > 0) fmt(pos) + " / " + fmt(len) else (b.duration ?: "—"), HearthType.caption, c.textSecondary)
            }
            error?.let { T(it, HearthType.caption, c.error, Modifier.padding(start = 4.dp)) }
        }
    }
}

// ---------- device ----------

@Composable
fun DeviceView(b: DeviceBlock) {
    val c = Hearth.colors; val env = LocalReplyEnv.current; val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<DeviceState?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(true) }
    fun run(block: suspend () -> DeviceState) {
        busy = true
        scope.launch {
            try { state = block(); error = null } catch (e: DeviceException) { error = e.message } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            busy = false
        }
    }
    fun load() { val api = env.devices; if (api == null) { error = "Devices aren't available"; busy = false } else run { api.get(b.entity) } }
    fun act(action: String, data: Map<String, Double> = emptyMap()) { env.devices?.let { api -> run { api.act(b.entity, action, data, env.session) } } }
    LaunchedEffect(b.entity) { load() }
    val s = state
    val usable = s != null && error == null && !busy
    val viewOnly = s != null && (s.readonly || s.controls.isEmpty())
    B18Plate {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    T(s?.name ?: b.name ?: b.entity, HearthType.title, if (error != null) c.textMuted else c.text, maxLines = 1)
                    T(if (busy && s == null) "Loading" else s?.display?.ifEmpty { s.state } ?: "", HearthType.body, c.textSecondary, maxLines = 1)
                }
                TextAction("Refresh", { load() }, enabled = !busy)
            }
            error?.let { Row(verticalAlignment = Alignment.CenterVertically) { T(it, HearthType.caption, c.error, Modifier.weight(1f)); TextAction("Retry", { load() }) } }
            val enabled = usable && !viewOnly
            s?.controls?.forEach { ctl -> DeviceControlRow(ctl, enabled, ::act) }
            if (s == null || viewOnly) Box(Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(RoundedCornerShape(8.dp)).background(c.raised), contentAlignment = Alignment.Center) {
                T(if (s != null && s.readonlyReason == "safety") "View only (safety)" else "View only", HearthType.caption, c.textMuted)
            }
            s?.details?.forEach { (k, v) -> Row(Modifier.fillMaxWidth()) { T(k, HearthType.caption, c.textMuted, Modifier.weight(1f)); T(v, HearthType.caption, c.textSecondary) } }
        }
    }
}

@Composable
private fun DeviceControlRow(ctl: DeviceControl, enabled: Boolean, act: (String, Map<String, Double>) -> Unit) {
    val c = Hearth.colors
    when (ctl) {
        is DeviceControl.Toggle -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            T(if (ctl.on) "On" else "Off", HearthType.rowTitle, modifier = Modifier.weight(1f))
            Switch(ctl.on, { act(if (it) "turn_on" else "turn_off", emptyMap()) }, enabled = enabled,
                colors = SwitchDefaults.colors(checkedTrackColor = c.accent, checkedThumbColor = c.onAccent, uncheckedTrackColor = c.track, uncheckedThumbColor = c.textSecondary, uncheckedBorderColor = c.track, disabledCheckedTrackColor = c.accentMuted, disabledUncheckedTrackColor = c.track, disabledUncheckedBorderColor = c.track))
        }
        is DeviceControl.Level -> {
            var v by remember(ctl.value) { mutableFloatStateOf(ctl.value.toFloat()) }
            Column {
                Row(Modifier.fillMaxWidth()) { T(ctl.label, HearthType.caption, c.textSecondary, Modifier.weight(1f)); T(Blocks18.plain(v.toDouble()) + (if (ctl.unit.isNotEmpty()) " " + ctl.unit else ""), HearthType.caption, c.text) }
                if (ctl.stepper) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PillButton("−", { val n = (v - ctl.step).coerceAtLeast(ctl.min); v = n.toFloat(); act(ctl.action, mapOf(ctl.field to n)) }, enabled = enabled && v > ctl.min)
                    PillButton("+", { val n = (v + ctl.step).coerceAtMost(ctl.max); v = n.toFloat(); act(ctl.action, mapOf(ctl.field to n)) }, enabled = enabled && v < ctl.max)
                } else Slider(
                    v, { v = it }, valueRange = ctl.min.toFloat()..ctl.max.toFloat(), enabled = enabled, onValueChangeFinished = { act(ctl.action, mapOf(ctl.field to Math.round(v / ctl.step) * ctl.step.toDouble())) },
                    colors = SliderDefaults.colors(thumbColor = c.accent, activeTrackColor = c.accent, inactiveTrackColor = c.track, disabledThumbColor = c.track, disabledActiveTrackColor = c.track, disabledInactiveTrackColor = c.track),
                )
            }
        }
        is DeviceControl.Buttons -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { ctl.buttons.forEach { (label, action) -> PillButton(label, { act(action, emptyMap()) }, enabled = enabled) } }
        is DeviceControl.Button -> PillButton(ctl.label, { act(ctl.action, emptyMap()) }, enabled = enabled)
    }
}

// ---------- details ----------

@Composable
fun DetailsView(b: DetailsBlock, index: Int) {
    val c = Hearth.colors
    var open by remember { mutableStateOf(false) }
    val blocks = remember(b.body) { Markdown.parse(b.body, inDetails = true) }
    FindOpens({ FindWords.inDetails(b.body) }) { open = true }
    Column(Modifier.fillMaxWidth().groupPart(first = true, last = true)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = if (open) "Close" else "Open") { open = !open }.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            T(b.summary, HearthType.rowTitle, modifier = Modifier.weight(1f))
            dev.dickey.hearth.ui.components.FoldMark(open)
        }
        if (open) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            blocks.forEachIndexed { i, blk -> BlockView(blk, 1000 * (index + 1) + i) }
        }
    }
}

// ---------- diff ----------

@Composable
fun DiffView(b: DiffBlock) {
    val c = Hearth.colors
    val adds = b.lines.count { it.kind == DiffKind.Add }; val dels = b.lines.count { it.kind == DiffKind.Del }
    Column(Modifier.fillMaxWidth().groupPart(first = true, last = true).padding(vertical = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            T(b.title ?: "Diff", HearthType.caption, c.textSecondary, Modifier.weight(1f), maxLines = 1)
            T("+$adds", HearthType.caption, c.success); Spacer(Modifier.width(8.dp)); T("−$dels", HearthType.caption, c.error)
        }
        Column(Modifier.fillMaxWidth()) {
            b.lines.forEach { l ->
                val bg = when (l.kind) { DiffKind.Add -> c.success.copy(alpha = 0.12f); DiffKind.Del -> c.error.copy(alpha = 0.12f); else -> Color.Transparent }
                val fg = when (l.kind) { DiffKind.Header -> c.textMuted; DiffKind.Hunk -> c.info; DiffKind.Context -> c.textSecondary; DiffKind.Add -> c.success; DiffKind.Del -> c.error }
                M3Text(l.text.ifEmpty { " " }, style = HearthType.body.copy(fontFamily = FontFamily.Monospace), color = fg, modifier = Modifier.fillMaxWidth().background(bg).padding(horizontal = 16.dp, vertical = 2.dp))
            }
        }
    }
}

// ---------- timeline ----------

@Composable
fun TimelineView(b: TimelineBlock) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth()) {
        b.title?.let { T(it, HearthType.title, modifier = Modifier.padding(bottom = 8.dp)) }
        b.events.forEachIndexed { i, e ->
            val first = i == 0; val last = i == b.events.lastIndex
            Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min)) {
                Box(Modifier.width(24.dp).fillMaxHeightCompat().drawBehind {
                    val x = size.width / 2; val dotY = 12.dp.toPx()
                    if (!first) drawLine(c.track, Offset(x, 0f), Offset(x, dotY), 2.dp.toPx())
                    if (!last) drawLine(c.track, Offset(x, dotY), Offset(x, size.height), 2.dp.toPx())
                    drawCircle(c.accent, 5.dp.toPx(), Offset(x, dotY))
                })
                Column(Modifier.padding(start = 8.dp, bottom = if (last) 0.dp else 14.dp)) {
                    T(e.whenText, HearthType.caption, c.textMuted)
                    T(e.title, HearthType.rowTitle)
                    e.detail?.let { T(it, HearthType.body, c.textSecondary) }
                }
            }
        }
    }
}

private fun Modifier.fillMaxHeightCompat() = this.fillMaxHeight()

// ---------- compare ----------

@Composable
fun CompareView(b: CompareBlock) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().groupPart(first = true, last = true).padding(vertical = 8.dp)) {
        b.title?.let { T(it, HearthType.title, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
        // A long word in front of the rows ("Recommended") gets the room it needs before it is broken.
        val side = (b.rows.maxOfOrNull { r -> r.first.split(' ', '-', '/').maxOf { it.length } } ?: 0).let { (it * 0.07f * androidx.compose.ui.platform.LocalDensity.current.fontScale).coerceIn(0.7f, 1.05f) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            Spacer(Modifier.weight(side))
            listOf(b.left, b.right).forEachIndexed { i, n ->
                Column(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 6.dp), horizontalAlignment = Alignment.Start) {
                    T(n, HearthType.label, if (b.pick == i) c.accentText else c.text)
                    if (b.pick == i) T("Pick", HearthType.caption, c.accentText)
                }
            }
        }
        b.rows.forEach { (label, l, r) ->
            androidx.compose.material3.HorizontalDivider(color = c.hairline)
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                T(label, HearthType.caption, c.textMuted, Modifier.weight(side).padding(horizontal = 8.dp, vertical = 10.dp))
                listOf(l, r).forEachIndexed { i, v -> T(v, HearthType.body, if (b.pick == i) c.accentText else c.text, Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 10.dp)) }
            }
        }
    }
}

// ---------- steps ----------

@Composable
fun StepsView(b: StepsBlock) {
    val c = Hearth.colors; val env = LocalReplyEnv.current
    val id = blockId(b.index)
    var at by remember(id) { mutableIntStateOf(env.blocks.get("steps:$id")?.toIntOrNull() ?: 0) }   // b.steps.size = done
    fun go(n: Int) { at = n; env.blocks.put("steps:$id", n.toString()) }
    val n = b.steps.size; val done = at >= n
    // Every step is there to read at once; the one the person is at stands out and has the buttons under it.
    Column(Modifier.fillMaxWidth().groupPart(first = true, last = true).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            T(b.title.orEmpty(), HearthType.title, modifier = Modifier.weight(1f))
            T(if (done) "Done" else "Step ${at + 1} of $n", HearthType.caption, c.textMuted, Modifier.padding(top = 3.dp))
        }
        b.steps.forEachIndexed { i, (t, more) ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(scaled(24)).clip(CircleShape).background(if (i == at) c.accent else c.raised), contentAlignment = Alignment.Center) {
                    if (i < at) IconMark("check", c.accentText, scaled(14)) else T("${i + 1}", HearthType.caption, if (i == at) c.onAccent else c.textSecondary)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    T(t, HearthType.rowTitle.copy(fontWeight = if (i == at) androidx.compose.ui.text.font.FontWeight.SemiBold else null), if (i < at) c.textSecondary else c.text)
                    more?.let { T(it, HearthType.body, if (i < at) c.textMuted else c.textSecondary) }
                    if (i == at) Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillButton(if (at == n - 1) "Done" else "Next", { go(at + 1) })
                        if (at > 0) PillButton("Back", { go(at - 1) }, quiet = true)
                    }
                }
            }
        }
        if (done) PillButton("Restart", { go(0) }, quiet = true)
    }
}

// ---------- gauge ----------

/** A value against a limit: the bar is gold under its threshold and red past it; the tick marks where the threshold sits. */
@Composable
fun GaugeView(b: GaugeBlock) {
    val c = Hearth.colors
    val fill = Blocks18.gaugeFill(b); val mark = Blocks18.gaugeMark(b); val over = Blocks18.gaugeOver(b)
    Column(Modifier.fillMaxWidth().groupPart(first = true, last = true).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        b.title?.let { T(it, HearthType.rowTitle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)) }
        KvRow(b.label, Blocks18.plain(b.value) + b.unit, HearthType.title, HearthType.body, c.text, c.textSecondary)
        Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(c.track), contentAlignment = Alignment.CenterStart) {
            Box(Modifier.fillMaxWidth(fill).height(10.dp).clip(RoundedCornerShape(5.dp)).background(if (over) c.error else c.accent))
            mark?.let { Box(Modifier.fillMaxWidth(it).height(10.dp), contentAlignment = Alignment.CenterEnd) {
                Box(Modifier.width(2.dp).height(16.dp).clip(RoundedCornerShape(1.dp)).background(c.textMuted))
            } }
        }
        Row(Modifier.fillMaxWidth()) {
            T(Blocks18.plain(b.min), HearthType.caption, c.textMuted)
            Spacer(Modifier.weight(1f))
            T(Blocks18.plain(b.max), HearthType.caption, c.textMuted)
        }
        b.threshold?.let { T(if (over) "Over the limit of ${Blocks18.plain(it)}${b.unit}" else "Limit ${Blocks18.plain(it)}${b.unit}", HearthType.caption, if (over) c.error else c.textMuted) }
        b.note?.let { T(it, HearthType.caption, c.textSecondary) }
    }
}

// ---------- sources ----------

@Composable
fun SourcesView(b: SourcesBlock) {
    val c = Hearth.colors; val env = LocalReplyEnv.current; val uri = androidx.compose.ui.platform.LocalUriHandler.current; val scope = rememberCoroutineScope()
    var line by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().groupPart(first = true, last = true)) {
        b.items.forEachIndexed { i, s ->
            if (i > 0) androidx.compose.material3.HorizontalDivider(color = c.hairline)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = if (s.isFile) "Save ${s.title}" else "Open ${s.title}") {
                    if (s.isFile) scope.launch { line = if (env.saveFile(Markdown.safePath(s.target).orEmpty(), s.target.substringAfterLast('/'))) "Saved to Downloads" else "Couldn't get that file" }
                    else runCatching { uri.openUri(s.target) }
                }.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(24.dp).clip(CircleShape).background(c.raised), contentAlignment = Alignment.Center) { T((i + 1).toString(), HearthType.caption, c.textSecondary) }
                Column(Modifier.weight(1f)) {
                    T(s.title, HearthType.rowTitle, maxLines = 1)
                    T(s.note ?: if (s.isFile) s.target.substringAfterLast('/') else s.target.removePrefix("https://").substringBefore('/'), HearthType.caption, c.textSecondary, maxLines = 1)
                }
                T(if (s.isFile) "↓" else "↗", HearthType.rowTitle, c.textMuted)
            }
        }
        line?.let { T(it, HearthType.caption, c.textMuted, Modifier.padding(16.dp)) }
    }
}
