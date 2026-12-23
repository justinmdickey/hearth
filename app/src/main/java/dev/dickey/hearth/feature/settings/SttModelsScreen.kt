package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.SttModelsState
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.LoadLine
import dev.dickey.hearth.ui.components.OpenRow
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import dev.dickey.hearth.voice.SttChoice
import dev.dickey.hearth.voice.SttModel
import dev.dickey.hearth.voice.SttModelLogic
import kotlinx.coroutines.launch

/** [ownAddress]: a speech address of the app's own is set. [profile]: whose choice this is, when there is more than one profile. */
data class SttModelsUi(val state: SttModelsState = SttModelsState(), val chosen: SttChoice = SttChoice.Default, val ownAddress: Boolean = false, val profile: String? = null)

class SttModelsActions(val onPick: (SttChoice) -> Unit = {}, val onOwn: () -> Unit = {}, val onRetry: () -> Unit = {}, val onBack: () -> Unit = {})

/** What a profile dictates with. Live models first; then what transcribes after you stop, by provider. */
@Composable
fun SttModelsContent(ui: SttModelsUi, a: SttModelsActions) {
    val c = Hearth.colors
    var q by rememberSaveable { mutableStateOf("") }
    val list = ui.state.list
    val all = list?.models.orEmpty()
    val shown = remember(all, q) { SttModelLogic.search(all, q) }
    val live = remember(shown) { SttModelLogic.groups(shown.filter { it.live }) }
    val nameLive = remember(all) { all.filter { it.live }.distinctBy { it.provider }.size > 1 }
    val after = remember(shown) { SttModelLogic.groups(shown.filter { !it.live }) }
    val searching = q.isNotBlank()
    Column(Modifier.fillMaxSize()) {
        AppHeader("Speech to text", onBack = a.onBack)
        LoadLine(ui.state.loading)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp)) {
            if (ui.profile != null) item("profile") { Text("For ${ui.profile}", style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            if (ui.state.problem != null) item("problem") {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(ui.state.problem, style = HearthType.body, color = c.error, modifier = Modifier.weight(1f)); TextAction("Try again", a.onRetry)
                }
            }
            if (all.size > SttModelLogic.SEARCH_FROM) item("search") { SearchField(q) { q = it } }
            if (!searching || live.isNotEmpty()) item("h-live") { Label("Live") }
            if (!searching) item("default") { PickRow(SttModelLogic.DEFAULT, ui.chosen == SttChoice.Default) { a.onPick(SttChoice.Default) } }
            // Offline the choice still shows, though the list could not be read.
            val kept = ui.chosen as? SttChoice.Model
            if (!searching && kept != null && all.none { it.id == kept.id }) item("kept") { PickRow(kept.label, true) {} }
            live.forEach { (provider, models) ->
                // One provider needs no name; with more, each has its own.
                if (nameLive) item("lp:$provider") { Provider(provider) }
                items(models, key = { "l:" + it.id }) { m -> PickRow(m.label, (ui.chosen as? SttChoice.Model)?.id == m.id) { a.onPick(SttChoice.Model(m.id, m.label, m.provider)) } }
            }
            if (searching && shown.isEmpty()) item("none") { Text("No matches", style = HearthType.body, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp)) }
            if (after.isNotEmpty() || (ui.ownAddress && !searching)) item("h-after") { Label("After you stop") }
            if (ui.ownAddress && !searching) item("own") { PickRow(SttModelLogic.OWN, ui.chosen == SttChoice.Own) { a.onPick(SttChoice.Own) } }
            if (after.isNotEmpty()) item("cant") { Text("Dictation can't use these yet.", style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            after.forEach { (provider, models) ->
                item("p:$provider") { Provider(provider) }
                items(models, key = { "a:" + it.id }) { OffRow(it) }
            }
            if (!searching && !list?.unreachable.isNullOrEmpty()) item("unreachable") {
                Text("Can't reach ${list!!.unreachable.joinToString(", ")} right now.", style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
            }
            if (!searching) item("address") {
                Box(Modifier.padding(top = 24.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface)) { OpenRow(if (ui.ownAddress) "Change own address" else "Use your own address", onClick = a.onOwn) }
            }
        }
    }
}

@Composable
private fun Provider(name: String) = Text(name, style = HearthType.body, color = Hearth.colors.textSecondary, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp).semantics { heading() })

@Composable
private fun Label(t: String) = Text(t.uppercase(), style = HearthType.settingsLabel, color = Hearth.colors.textMuted, modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp).semantics { heading() })

@Composable
private fun PickRow(label: String, on: Boolean, onClick: () -> Unit) {
    val c = Hearth.colors
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(14.dp)).background(if (on) c.accentMuted else c.surface)
            .selectable(on, role = Role.RadioButton, onClick = onClick).heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = HearthType.rowTitle, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (on) HIcon(HIcons.Check, null, c.accentText, size = 20.dp)
    }
}

/** A model that is there but that nothing can dictate with: to be seen, not tapped. */
@Composable
private fun OffRow(m: SttModel) = Text(m.label, style = HearthType.rowTitle, color = Hearth.colors.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))

@Composable
private fun SearchField(q: String, onChange: (String) -> Unit) {
    val c = Hearth.colors
    BasicTextField(
        q, onChange, singleLine = true, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).semantics { contentDescription = "Search models" },
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(c.surface).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                if (q.isEmpty()) Text("Search models", style = HearthType.rowTitle, color = c.textMuted); inner()
            }
        },
    )
}

/** Speech to text in Settings. A server that does not list its models has only the address screen, as before. */
@Composable
fun SttRoute(container: AppContainer, onAddress: () -> Unit, onBack: () -> Unit) {
    val ps by container.projects.state.collectAsState()
    if (!ps.features.voiceModels) { SttScreen(container, onBack); return }
    val profiles by container.profiles.state.collectAsState()
    val active = profiles.active
    val state by container.sttModels.state.collectAsState()
    val own by container.settings.stt.collectAsState(SttConfig())
    val stored by remember(active) { container.sttModels.choice(active) }.collectAsState(null)
    LaunchedEffect(active) { container.sttModels.load(active) }
    SttModelsContent(
        SttModelsUi(if (state.profile == (active ?: "personal")) state else SttModelsState(loading = true), SttModelLogic.effective(true, stored, own.enabled), own.enabled,
            profiles.current?.name?.takeIf { profiles.available == true && profiles.profiles.count { p -> !p.archived } > 1 }),
        SttModelsActions(onPick = { container.scope.launch { container.sttModels.choose(active, it) } }, onOwn = onAddress, onRetry = { container.scope.launch { container.sttModels.load(active) } }, onBack = onBack),
    )
}
