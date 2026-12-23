package dev.dickey.hearth.feature.profiles

import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import java.util.Locale

object ModelFormat {
    /** "262K", "1M", "8K": the context window in a word. */
    fun window(n: Long?): String? = when {
        n == null || n <= 0 -> null                       // unknown: callers show a dash
        n >= 1_000_000 -> (n / 100_000).let { if (it % 10 == 0L) "${it / 10}M" else "${it / 10}.${it % 10}M" }
        n >= 1000 -> "${Math.round(n / 1000.0)}K"
        else -> n.toString()
    }
    private fun usd(v: Double) = if (v >= 10) String.format(Locale.US, "$%.0f", v) else String.format(Locale.US, "$%.2f", v).trimEnd('0').trimEnd('.').let { if (it == "$") "$0" else it }
    /** "Free" at zero, "$0.3 / $1.2" (in / out, per million tokens), or null when the server gave no price. */
    fun price(m: ModelInfo): String? = when {
        m.free -> "Free"
        m.costIn == null && m.costOut == null -> null
        m.costIn == m.costOut -> usd(m.costIn ?: 0.0) + " per M"
        else -> usd(m.costIn ?: 0.0) + " / " + usd(m.costOut ?: 0.0) + " per M"
    }
    fun line(m: ModelInfo): String = listOfNotNull(window(m.contextWindow) ?: "—", price(m)).joinToString(" · ")
    private val FAMILY_FIRST = Regex("^claude-([a-z]{3,12})-(\\d{1,2})(?:[-.](\\d{1,2}))?(?:-\\d{8})?$")
    private val VERSION_FIRST = Regex("^claude-(\\d{1,2})(?:[-.](\\d{1,2}))?-([a-z]{3,12})(?:-\\d{8})?$")
    /**
     * "Opus 5.6" from a full Claude id (claude-opus-5-6, claude-opus-4-1-20250805, claude-3-5-sonnet-20241022, with or without [1m]).
     * Null for any other shape: an unknown version is never guessed.
     */
    fun versionName(fullId: String?): String? {
        val bare = fullId?.trim()?.removeSuffix("[1m]") ?: return null
        val (family, major, minor) = FAMILY_FIRST.matchEntire(bare)?.let { Triple(it.groupValues[1], it.groupValues[2], it.groupValues[3]) }
            ?: VERSION_FIRST.matchEntire(bare)?.let { Triple(it.groupValues[3], it.groupValues[1], it.groupValues[2]) } ?: return null
        return family.replaceFirstChar { it.uppercase() } + " " + major + (if (minor.isEmpty()) "" else ".$minor")
    }
    /** Aliases that stand for two models or for whatever is best: one version would be wrong for them. */
    private fun oneModel(id: String) = id.removeSuffix("[1m]").lowercase() !in setOf("opusplan", "best")
    /** The version a Claude Code row is right now: what the server says, else read from the full id it ran as (an older server). Null = not known. */
    fun version(m: ModelInfo): String? = if (m.provider != "claude-code" || !oneModel(m.id)) null else m.versionName ?: versionName(m.resolvedModel) ?: versionName(m.id)
    /** The row's name: "Opus 5.6" when the version is known, else the plain name ("Opus", "Opus Plan", "Qwen4-35B-A3B"). */
    fun title(m: ModelInfo): String = version(m)?.let { it + if (m.id.endsWith("[1m]", ignoreCase = true)) " 1M" else "" } ?: shortModelName(m.id, m.name) ?: m.name
    /**
     * The small line under the name. Claude Code rows have none when the version is in the name (the name is not said twice);
     * a full id of a shape that could not be read is still shown. Other models: the full name when it differs from the short one.
     */
    fun caption(m: ModelInfo): String? = when {
        // Opus Plan and "best" stand for more than one model: one id underneath would be wrong; the description says both.
        m.provider == "claude-code" -> if (version(m) != null || !oneModel(m.id)) null else m.resolvedModel?.takeIf { it.isNotBlank() && it != m.id }
        else -> m.resolvedModel?.takeIf { it.isNotBlank() && it != m.id } ?: m.name.takeIf { shortModelName(m.id, m.name) != it }
    }
    /**
     * What a chat calls its model (the bar, the context card, the header). [ran] is the full id that answered in this chat, when the
     * server said: it wins, so a finished chat names the version that really answered. Else the listed row's name, else [fallbackName].
     */
    fun chatLabel(ref: ModelRef?, ran: String?, listed: ModelInfo?, fallbackName: String? = null): String? {
        val id = ref?.modelId
        val here = if (id != null && oneModel(id) && ref.provider == "claude-code") versionName(ran) else null
        val name = here ?: listed?.let(::title) ?: shortModelName(id, listed?.name ?: fallbackName) ?: return null
        return if (name.length > 18) name.take(17).trimEnd() + "…" else name
    }
    /** The second line: "Most capable · 200K" for a described model, else the window and price. */
    fun detail(m: ModelInfo): String = if (m.description != null) listOfNotNull(m.description, window(m.contextWindow)).joinToString(" · ") else line(m)
    /** "just now", "12 min ago", "3 h ago", "2 d ago"; "never" when unknown. */
    fun ago(iso: String?, now: Long = System.currentTimeMillis()): String {
        val t = runCatching { java.time.Instant.parse(iso).toEpochMilli() }.getOrNull() ?: return "never"
        val m = ((now - t) / 60_000).coerceAtLeast(0)
        return when { m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 1440 -> "${m / 60} h ago"; else -> "${m / 1440} d ago" }
    }
    /**
     * The name to show: no vendor prefix ("Anthropic: Claude Opus 5.5" and "anthropic/claude-opus-5.5" both become "Opus 5.5"),
     * claude-code ids opus/sonnet/haiku/fable capitalised, "auto" aliases as "Auto". Pure; the full name stays in the picker's second line.
     */
    fun shortModelName(id: String?, name: String?): String? {
        var n = (name?.takeIf { it.isNotBlank() } ?: id?.takeIf { it.isNotBlank() } ?: return null).trim()
        // "Vendor: Model" (OpenRouter display names) and "vendor/model" (ids).
        if (": " in n) n = n.substringAfter(": ").trim()
        n = n.substringAfterLast('/').trim()
        // Claude Code's long-context suffix: opus[1m], claude-opus-5-5[1m] read "Opus 1M", "Opus 5.5 1M".
        val oneM = n.endsWith("[1m]", ignoreCase = true)
        if (oneM) n = n.dropLast(4).trim()
        val tail = if (oneM) " 1M" else ""
        CLAUDE_ALIASES[n.lowercase()]?.let { return it + tail }
        val lower = n.lowercase()
        if (lower.startsWith("claude")) {
            val rest = n.drop(6).trimStart('-', ' ', '_')
            // "Claude (best available)": what is in the brackets, as a phrase.
            if (rest.startsWith("(") && rest.endsWith(")")) return rest.trim('(', ')').trim().replaceFirstChar { it.uppercase() }.ifBlank { null }?.plus(tail)
            // Ids come as claude-opus-5.5 / claude-3.5-sonnet / claude-opus-4-1; names as "Claude Opus 5.5".
            n = rest.split('-', ' ').filter { it.isNotEmpty() }.joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }.replace(Regex("(\\d) (\\d)"), "$1.$2")
        } else if (n.all { it.isLowerCase() || it.isDigit() || it == '-' || it == '.' || it == '_' } && n.isNotEmpty() && n.length <= 8 && !n.any { it.isDigit() }) {
            n = n.replaceFirstChar { it.uppercase() }    // opus, sonnet, haiku, fable, auto
        }
        return n.ifBlank { null }?.plus(tail)
    }
    /** Claude Code aliases that are not a plain family name. */
    private val CLAUDE_ALIASES = mapOf("best" to "Best available", "opusplan" to "Opus Plan")
    /** The name for the chat bar: no vendor prefix, 18 letters at most. */
    fun short(name: String?, id: String?): String? {
        val n = shortModelName(id, name) ?: return null
        return if (n.length > 18) n.take(17).trimEnd() + "…" else n
    }
    /** Models matching [q] (name, id or provider), in order. */
    fun search(models: List<ModelInfo>, q: String): List<ModelInfo> = if (q.isBlank()) models else q.trim().lowercase().let { t -> models.filter { t in it.name.lowercase() || t in it.id.lowercase() || t in it.provider.lowercase() } }
}

/** Pick the model for this conversation. [picked] is the model just chosen: the sheet then offers to make it the profile's default. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelSheet(
    models: List<ModelInfo>, providerNames: Map<String, String>, current: ModelRef?, recent: List<ModelRef>, profileName: String?,
    picked: ModelInfo?, defaulted: Boolean, onPick: (ModelInfo) -> Unit, onMakeDefault: () -> Unit, onDismiss: () -> Unit, error: String? = null, refreshing: Boolean = false, onRefresh: () -> Unit = {}, onClear: (() -> Unit)? = null,
    allowed: Boolean = false, locked: String? = null, onLogins: (() -> Unit)? = null, onBlocked: ((String) -> Unit)? = null, onConnectors: (() -> Unit)? = null,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Hearth.colors.background, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), sheetGesturesEnabled = false) {   // a pull down refreshes the list; tap outside or Back closes
        ModelPickerContent(models, providerNames, current, recent, profileName, picked, defaulted, onPick, onMakeDefault, error, refreshing, onRefresh, onClear, allowed, locked, onLogins, onBlocked, onConnectors)
    }
}

@Composable
fun ModelPickerContent(
    models: List<ModelInfo>, providerNames: Map<String, String>, current: ModelRef?, recent: List<ModelRef>, profileName: String?,
    picked: ModelInfo?, defaulted: Boolean, onPick: (ModelInfo) -> Unit, onMakeDefault: () -> Unit, error: String? = null, refreshing: Boolean = false, onRefresh: () -> Unit = {}, onClear: (() -> Unit)? = null,
    /** 1.29: [models] says what this profile may use ([ModelInfo.usable]): both engines are listed, grouped by provider, and what is switched off is left out. */
    allowed: Boolean = false,
    /** Why nothing can be picked now (a run is working); the rows are shown muted. */
    locked: String? = null,
    onLogins: (() -> Unit)? = null, onBlocked: ((provider: String) -> Unit)? = null,
    /** The connectors of the Claude account: only for a chat that Claude answers. */
    onConnectors: (() -> Unit)? = null,
) {
    val c = Hearth.colors
    var q by remember { mutableStateOf("") }
    val shown = remember(models, q) { ModelFormat.search(models, q) }
    val recents = remember(shown, recent, allowed) { if (q.isNotBlank()) emptyList() else recent.mapNotNull { r -> shown.firstOrNull { it.ref == r && (!allowed || it.usable != false) } } }
    val pick = remember(shown, providerNames, allowed) { if (allowed) dev.dickey.hearth.feature.chat.HandoffLogic.groups(shown, providerNames) else emptyList() }
    val tap: (ModelInfo) -> Unit = if (locked != null) ({}) else onPick
    val groups = remember(shown) { shown.groupBy { it.provider }.entries.sortedBy { (providerNamesKey(it.key)) } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (picked != null) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.accentMuted).padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Using ${picked.name}", style = HearthType.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (profileName != null) { if (defaulted) Text("Default for $profileName ✓", style = HearthType.caption, color = c.accentText, modifier = Modifier.padding(end = 12.dp)) else TextAction("Make default for $profileName", onMakeDefault) }
            }
        }
        if (error != null) Text(error, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 8.dp))
        BasicTextField(
            q, { q = it }, singleLine = true, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search models" },
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(c.surface).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                    if (q.isEmpty()) Text("Search models", style = HearthType.rowTitle, color = c.textMuted); inner()
                }
            },
        )
        if (onConnectors != null) TextAction("Connectors", onConnectors)
        if (onClear != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { TextAction("Use the server default", onClear) }
        if (locked != null) Text(locked, style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 8.dp))
        if (shown.isEmpty()) Text(if (models.isEmpty()) "No models yet" else "No matches", style = HearthType.body, color = c.textMuted, modifier = Modifier.padding(vertical = 24.dp, horizontal = 8.dp))
        androidx.compose.material3.pulltorefresh.PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
        LazyColumn(Modifier.fillMaxWidth().alpha(if (locked != null) 0.5f else 1f)) {
            if (recents.isNotEmpty()) { item("h-recent") { Header("Recent") }; items(recents, key = { "r:" + it.provider + it.id }) { Row(it, current, tap) } }
            if (allowed) pick.forEach { g ->
                item("h-${g.provider}") { Header(g.title) }
                if (g.blocked != null) item("b-${g.provider}") { BlockedRow(g.title.substringBefore(" · "), g.blocked, onBlocked?.let { f -> { f(g.provider) } }) }
                else items(g.models, key = { "m:" + it.provider + "/" + it.id }) { Row(it, current, tap) }
            } else groups.forEach { (prov, list) ->
                item("h-$prov") { Header(providerNames[prov] ?: prov) }
                items(list, key = { "m:" + it.provider + "/" + it.id }) { Row(it, current, tap) }
            }
            if (onLogins != null) item("logins") { Row(Modifier.fillMaxWidth().padding(top = 8.dp)) { TextAction("Models and logins", onLogins) } }
        }
        }
    }
}

private fun providerNamesKey(id: String) = id.lowercase()

/** A provider that is on for the profile but cannot answer: one muted row that says why, instead of its models. */
@Composable
private fun BlockedRow(name: String, why: String, onClick: (() -> Unit)?) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().heightIn(min = 56.dp).then(if (onClick != null) Modifier.clickable(onClickLabel = "Open details", onClick = onClick) else Modifier).padding(horizontal = 8.dp, vertical = 8.dp).semantics(mergeDescendants = true) {}) {
        Text(name, style = HearthType.rowTitle, color = c.textMuted)
        Text(why, style = HearthType.caption, color = c.textMuted)
    }
}

@Composable
private fun Header(t: String) {
    Text(t.uppercase(), style = HearthType.settingsLabel, color = Hearth.colors.textMuted, modifier = Modifier.padding(start = 8.dp, top = 12.dp, bottom = 4.dp))
}

@Composable
private fun Row(m: ModelInfo, current: ModelRef?, onPick: (ModelInfo) -> Unit) {
    val c = Hearth.colors
    val on = current == m.ref
    // 1.15: a model that failed with a model error stays tappable (it may work again), muted, with the reason.
    val off = m.available == false
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 2.dp).clip(RoundedCornerShape(14.dp)).background(if (on) c.accentMuted else c.surface)
            .clickable(role = Role.Button, onClickLabel = "Use ${m.name}") { onPick(m) }.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        dev.dickey.hearth.ui.components.ModelLogo(m.id, m.name, m.provider, if (off) c.textMuted else c.textSecondary, 20.dp, muted = off)
        Column(Modifier.weight(1f)) {
            Text(ModelFormat.title(m), style = HearthType.rowTitle.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), color = if (off) c.textMuted else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ModelFormat.caption(m)?.let { Text(it, style = HearthType.caption, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            if (off) Text(m.reason ?: "Didn't work last time", style = HearthType.caption, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            else ModelFormat.detail(m).takeIf { it.isNotEmpty() }?.let { Text(it, style = HearthType.caption, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        if (m.images) HIcon(HIcons.Image, "Takes images", c.textSecondary, size = 18.dp)
        if (on) Text("✓", style = HearthType.rowTitle, color = c.accentText)
    }
}
