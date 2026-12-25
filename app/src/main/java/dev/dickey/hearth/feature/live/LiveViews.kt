package dev.dickey.hearth.feature.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.LivesState
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.feature.shell.SheetItem
import dev.dickey.hearth.feature.shell.Snack
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.AskStep
import dev.dickey.hearth.ui.components.Asks
import dev.dickey.hearth.ui.components.Dot
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.GroupSwitchRow
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.block
import dev.dickey.hearth.ui.components.rowTap
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** This phone's time, moving on every half minute while it can be seen, and right at once when it comes back. */
@Composable
fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) { owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { now = System.currentTimeMillis(); delay(30_000) } } }
    return now
}

/** Tells the server that somebody looks at [profile]'s Home, once a minute and only while it is on screen. */
@Composable
fun LookAtLives(container: AppContainer, profile: String?) = LookWhileSeen(profile, container.lives::look)

/** The same for the page of [project]. */
@Composable
fun LookAtPage(container: AppContainer, project: String?) = LookWhileSeen(project, container.lives::lookAtPage)

/** [look] at [at] now and again after as many ms as it says, never from the background. */
@Composable
internal fun LookWhileSeen(at: String?, look: suspend (String) -> Long) {
    val owner = LocalLifecycleOwner.current
    val say by androidx.compose.runtime.rememberUpdatedState(look)
    LaunchedEffect(owner, at) { if (at != null) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) delay(say(at)) } }
}

/** One line is as high as the first of several: the dot then stands beside both. */
private val foot = HearthType.caption.copy(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))

/** How fresh a card is, small and quiet, and who wrote it ([by]) in the same line while there is room. With [onClick] it is one target for a finger. */
@Composable
fun LiveFoot(line: LiveLine, onClick: (() -> Unit)?, by: String? = null, /** In an answer: never a second line and no higher than one line of its text, so that it fits where "As of …" was written. */ oneLine: Boolean = false) {
    val c = Hearth.colors
    val tap = if (onClick != null) Modifier.reaches(48.dp).clip(RoundedCornerShape(8.dp)).rowTap(onClick, onClickLabel = "Refresh or switch off").testTag("live-line") else Modifier
    Box(tap.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = if (oneLine) Alignment.CenterVertically else Alignment.Top) {
            // Beside the first line, however many there are.
            if (line.warns) Box(if (oneLine) Modifier else Modifier.height(with(LocalDensity.current) { HearthType.caption.lineHeight.toDp() }), contentAlignment = Alignment.Center) { Dot(c.warning) }
            Text(if (by == null) line.words else LiveLogic.signed(line.words, by), style = if (oneLine) HearthType.caption else foot, color = if (line.warns) c.textSecondary else c.textMuted,
                maxLines = if (oneLine) 1 else Int.MAX_VALUE, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}

/** At least [height] for a finger, over what stands around it: it takes only the room of what it shows. */
private fun Modifier.reaches(height: Dp) = layout { inside, room ->
    val own = inside.minIntrinsicHeight(room.maxWidth)
    val all = inside.measure(room.copy(minHeight = maxOf(own, height.roundToPx())))
    layout(all.width, own) { all.place(0, (own - all.height) / 2) }
}

/** What can be done with a live card, from its line. [onRefresh] null = it is off, or at rest. */
@Composable
fun LiveMenu(title: String, onRefresh: (() -> Unit)?, /** What the server says about it. */ why: String? = null, more: @Composable () -> Unit = {}, onList: () -> Unit) = Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
    if (title.isNotEmpty()) Text(title, style = HearthType.title, color = Hearth.colors.text, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp).semantics { heading() })
    if (why != null) Text(why, style = HearthType.body, color = Hearth.colors.textSecondary, modifier = Modifier.padding(horizontal = 24.dp))
    Group(Modifier.padding(horizontal = GROUP_SIDE).padding(top = 8.dp)) {
        if (onRefresh != null) SheetItem(HIcons.Retry, LiveLogic.REFRESH, onRefresh)
        more()
        SheetItem(HIcons.Gear, LiveLogic.TITLE, onList)
    }
}

class LiveListActions(val onSwitch: (LiveWidget, Boolean) -> Unit = { _, _ -> }, val onRefresh: (LiveWidget) -> Unit = {}, val onDelete: (LiveWidget) -> Unit = {}, val onRetry: () -> Unit = {})

fun liveRoute(profile: String) = "profile/" + android.net.Uri.encode(profile) + "/live"

/** The page "Live cards" of a profile. */
@Composable
fun LiveCardsScreen(container: AppContainer, profile: String, onBack: () -> Unit) {
    val st by container.lives.state.collectAsState()
    val link by container.client.state.collectAsState()
    val layout by container.layout.state.collectAsState()
    // New values come with the layout; the list has the same ones.
    LaunchedEffect(profile, layout.layout) { container.lives.load(profile) }
    LaunchedEffect(profile) { container.client.connected.collect { container.lives.load(profile) } }
    fun act(f: suspend () -> String?) { container.scope.launch { f()?.let { container.snacks.tryEmit(Snack(it)) } } }
    Column(Modifier.fillMaxSize()) {
        AppHeader(LiveLogic.TITLE, onBack = onBack)
        LiveList(st, profile, rememberNow(), link is LinkState.Connected, LiveListActions(
            onSwitch = { w, on -> act { container.lives.switch(profile, w.live.id, on) } }, onRefresh = { w -> act { container.lives.refresh(profile, w.live.id) } },
            onDelete = { w -> act { container.lives.delete(profile, w.live.id) } }, onRetry = { container.scope.launch { container.lives.load(profile) } },
        ))
    }
}

@Composable
fun LiveList(st: LivesState, profile: String, now: Long, connected: Boolean, a: LiveListActions) {
    val all = st.lists[profile]
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var asking by rememberSaveable { mutableStateOf<String?>(null) }
    if (all == null) { if (st.problem != null) StateBlock(st.problem, action = "Try again", onAction = a.onRetry) else Text("Loading\u2026", style = HearthType.body, color = Hearth.colors.textSecondary, modifier = Modifier.padding(16.dp)); return }
    if (all.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(LiveLogic.NONE, style = HearthType.title, color = Hearth.colors.textSecondary)
            Text(LiveLogic.ASK_FOR_ONE, style = HearthType.body, color = Hearth.colors.textMuted, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
        }
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        for ((label, rows) in listOf(null to all.filter { it.placed }, LiveLogic.NOT_SHOWN to all.filter { !it.placed })) if (rows.isNotEmpty()) SettingsSection(label) {
            rows.forEach { w ->
                androidx.compose.runtime.key(w.live.id) {
                    val line = if (w.live.id in st.reading) LiveLine(LiveLogic.REFRESHING, false) else LiveLogic.line(w.live, now, connected, w.rests)
                    LiveRow(w, line, open == w.live.id, w.live.id !in st.changing, { open = if (open == w.live.id) null else w.live.id }, { a.onSwitch(w, it) }, { a.onRefresh(w) }) { asking = w.live.id }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
    all.firstOrNull { it.live.id == asking }?.let { w -> HSheet({ asking = null }) { AskStep(Asks.liveCard(w.name), { asking = null; a.onDelete(w) }) { asking = null } } }
}

/** One of them with its switch. Tapped, it opens: its script, and what can be done with it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveRow(w: LiveWidget, line: LiveLine, open: Boolean, enabled: Boolean, onOpen: () -> Unit, onSwitch: (Boolean) -> Unit, onRefresh: () -> Unit, onDelete: () -> Unit) = Column(Modifier.testTag("live-" + w.live.id)) {
    val c = Hearth.colors
    GroupSwitchRow(w.name, w.on, onSwitch, second = w.about.ifEmpty { null }, onOpen = onOpen, enabled = enabled, secondLines = 3, switchLabel = "Keep ${w.name} up to date", under = { LiveFoot(line, null) })
    if (open) Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
        if (w.script != null) {
            Text(LiveLogic.SCRIPT, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.padding(bottom = 4.dp))
            SelectionContainer { Text(w.script, style = HearthType.code, color = c.text, modifier = Modifier.fillMaxWidth().block().padding(12.dp)) }
        }
        FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (w.on && !w.rests) PillButton(LiveLogic.REFRESH, onRefresh, quiet = true)
            PillButton("Delete\u2026", onDelete, quiet = true, color = c.error)
        }
    }
}
