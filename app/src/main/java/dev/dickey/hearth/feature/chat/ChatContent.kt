package dev.dickey.hearth.feature.chat

import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.shell.ChatHeader
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.feature.shell.OfflineBar
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.reply.ReplyEnv
import dev.dickey.hearth.ui.components.Chevron
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.groupPart
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The words being dictated, drawn in the field: what was typed before the cursor, the spoken words, what was typed after it. */
data class DictView(val before: String, val settled: String, val partial: String, val after: String, val level: Float = 0f, val fallback: Boolean = false,
    /** What the dictation is doing, in a few words. Shown in the empty box; beside words only when it is not plain listening. */
    val status: String = "Listening") {
    private val spoken get() = dev.dickey.hearth.voice.joinWords(settled, partial)
    private val lead get() = if (spoken.isNotEmpty() && before.isNotEmpty() && !before.last().isWhitespace()) " " else ""
    private val trail get() = if (spoken.isNotEmpty() && after.isNotEmpty() && !after.first().isWhitespace()) " " else ""
    /** Where the grey part starts, and the whole text. */
    val settledEnd get() = before.length + lead.length + settled.length
    val spokenEnd get() = before.length + lead.length + spoken.length
    val text get() = before + lead + spoken + trail + after
    /** True once a word has settled: Send turns gold (a live model that went down settles nothing until stop). */
    val hasWords get() = settled.isNotBlank()
}

enum class MicLook { Ready, Grey }

data class ComposerState(
    val text: String = "",
    val attachments: List<ImageData> = emptyList(),
    /** Files on their way to the server, or there already, for the next message. */
    val files: List<dev.dickey.hearth.model.BoxFile> = emptyList(),
    val dictating: Boolean = false,
    /** Speech to text is set up (the mic works). Not set up: the mic stays, grey, and a tap opens that setting. */
    val dictationAvailable: Boolean = false,
    /** The person said no to the microphone. */
    val micDenied: Boolean = false,
    /** One line above the field ("Too large", "Couldn't transcribe"). */
    val notice: String? = null,
    val dict: DictView? = null,
    /** Dictations of this chat whose text has not come. */
    val recordings: dev.dickey.hearth.voice.WaitingRecordings? = null,
    /** Cursor to set when the text is changed from outside (-1 = at the end); [cursorSeq] says it is new. */
    val cursor: Int = -1,
    val cursorSeq: Int = 0,
    /** Typed while offline: waiting to go. */
    val outbox: List<String> = emptyList(),
    /** The command id of each waiting message, beside [outbox]: a message keeps one id however often it is sent (see SendIds). */
    val outboxIds: List<String> = emptyList(),
    /** The last dictation ended with a tap on the words: show the keyboard. */
    val edit: Boolean = false,
    /** Goes up when something asks for the message box ("Something else" on a question): the field is ready to type in. */
    val writeSeq: Int = 0,
    /** 1.15: the slash commands of this chat's profile (the server's catalogue, else /new and /compact). */
    val commands: List<dev.dickey.hearth.model.CommandEntry> = SlashCommands.BUILTIN,
    /** 1.15: one quiet line after a command did what was asked ("Effort: high"). */
    val quiet: String? = null,
    /** The waiting messages just came back into the box: Undo stands above it for a moment. */
    val tookBack: TookBack? = null,
) {
    /** What goes with the message: the pictures and the files that have arrived. */
    val goes: List<ImageData> get() = attachments + files.filter { it.ready }.mapNotNull { f -> f.sent?.let { ImageData.of(it) } }
}

class ChatActions(
    /** Is the layout of Home this one brought still in use, so that Undo means something? */
    val canUndoHome: (dev.dickey.hearth.feature.home.LayoutChange) -> Boolean = { false }, val onUndoHome: (dev.dickey.hearth.feature.home.LayoutChange) -> Unit = {},
    /** The live cards of this chat; null where the server has none in chats. */
    val cards: dev.dickey.hearth.feature.live.ChatCardsUi? = null,
    val onText: (String) -> Unit = {}, val onSend: () -> Unit = {}, val onStop: () -> Unit = {}, /** Tokens per second right now, for the line of a run. */ val speed: () -> Int? = { null }, /** Pick photos. */ val onAttach: () -> Unit = {},
    /** Pick any files, and the connectors of this chat's profile: each is null where it does not work, and then not in the + menu. */
    val onFile: (() -> Unit)? = null, val onConnectors: (() -> Unit)? = null, val onRemoveFile: (String) -> Unit = {}, val onRetryFile: (String) -> Unit = {},
    val onRemoveAttachment: (Int) -> Unit = {}, val onVoiceMode: () -> Unit = {},
    /** The mic was tapped; the argument is the cursor position in the field. */
    val onDictate: (cursor: Int) -> Unit = {},
    /** The dictated text was tapped: stop listening, cursor at this offset. */
    val onEditDictation: (offset: Int) -> Unit = {},
    val onOpenMicSettings: () -> Unit = {},
    val onRetryRecording: () -> Unit = {}, val onDropRecording: () -> Unit = {},
    val onCompact: () -> Unit = {},
    val onRetry: () -> Unit = {}, val onApprove: (id: String, allow: Boolean) -> Unit = { _, _ -> },
    /** "Always allow" for a connector's tool. */
    val onAlways: (id: String) -> Unit = {},
    /** Send a piece of text as a user message (choices, forms, the subagent card's Retry). */
    val onSendText: (String) -> Unit = {},
    val onMoreEarlier: () -> Unit = {},
    /** The profile on the Chat bar; null on a server without profiles. */
    val profile: dev.dickey.hearth.feature.profiles.ProfileUi? = null,
    /** The model's short name for the bar and the context sheet (null = unknown) and what a tap on it does. */
    val modelName: String? = null, val modelFamily: dev.dickey.hearth.ui.components.ModelFamily = dev.dickey.hearth.ui.components.ModelFamily.Other, val onModel: () -> Unit = {},
    /** 1.13: the header (menu, title, New chat) and the Try again on the offline bar. */
    val header: dev.dickey.hearth.feature.shell.ChatHeaderUi = dev.dickey.hearth.feature.shell.ChatHeaderUi(),
    /** Issue #6: drop the messages queued behind the running run. */
    val onClearQueue: () -> Unit = {}, val onUndoClear: () -> Unit = {},
    val onReconnect: () -> Unit = {},
    /** What the server says works in this chat; null until it has said. */
    val can: dev.dickey.hearth.model.ChatCan? = null,
    val onResendOutbox: (Int) -> Unit = {},
    /** 1.29: the line above the message box (a project's ship, a model that is switched off). */
    val aboveComposer: (@Composable () -> Unit)? = null,
    /** 1.29: a chat that changed engine shows its earlier parts folded above, then [head] (the handoff), then the part it runs in now. */
    val head: (@Composable () -> Unit)? = null,
    /** Retry on a message that a Stop left unsent (its number in [Transcript.unsent]). */
    val onResendUnsent: (Int) -> Unit = {},
    /** Remove on a message shown as not sent because nobody can know whether the server took it (a kept copy, see [KeptSend]). */
    val onRemoveUnsent: (Int) -> Unit = {},
    /** Drawn in place of the list while there is nothing yet (the new chat: profile chips and suggestions). */
    val empty: (@Composable () -> Unit)? = null,
    /** Read aloud: the message key that is being spoken (or null) and what a tap does. */
    val speaking: String? = null, val onSpeak: (key: String, text: String) -> Unit = { _, _ -> },
    /** 1.15: a popup row that runs at once (no arguments to type). */
    val onRunCommand: (dev.dickey.hearth.model.CommandEntry) -> Unit = {},
    /** The chat is not attached: the line that says the transcript is a saved copy. Null while it is current. */
    val saved: SavedLine? = null,
    /** What the agent asked in this chat and waits for, an answer to it, and "Something else" (the message box). */
    /** Change one's own message, or send it again ([change] false). Null where this chat cannot. */
    val onAgain: ((item: UserItem, change: Boolean) -> Unit)? = null,
    /** Ask about this chat without adding to it. Null where it cannot be done. [side]: one whose answer was not looked at yet. */
    val onSide: (() -> Unit)? = null, val side: dev.dickey.hearth.model.SideQuestion? = null, val onShowSide: (String) -> Unit = {},
    val questions: List<QuestionCard> = emptyList(), val onAnswer: (QuestionCard, String) -> Unit = { _, _ -> }, val onWrite: () -> Unit = {},
    /** The effort (thinking level) of this chat in a word, for the context sheet, and what a tap on it does. Null = the model has none to choose. */
    val effort: String? = null, val onEffort: () -> Unit = {},
    /** One short line under Connectors in the + menu: they are off while an own model answers. */
    val connectorsNote: String? = null,
    /** Who wrote each answer, by its key, in a chat where Claude and own models take turns. Empty: nothing is said. */
    val authors: Map<String, AnswerAuthor> = emptyMap(),
    /** Find in chat is open: its bar stands in place of the header. */
    val find: FindUi? = null,
)

/** The model of one answer as it is shown under it. */
data class AnswerAuthor(val name: String, val family: dev.dickey.hearth.ui.components.ModelFamily)

@Composable
fun ChatContent(connection: String?, chat: ChatState, now: Long, composer: ComposerState, a: ChatActions, env: ReplyEnv = ReplyEnv(), runElapsedSec: Long? = null) {
    val items = chat.transcript.items
    // What waits for the run to end was said too: an answer in it is not asked for again.
    val waiting = remember(chat.transcript.queued, chat.transcript.waiting) { chat.transcript.queueTexts() }
    val scoped = remember(env, items, waiting) { env.copy(userAfter = { key -> val i = items.indexOfFirst { it.key == key }; if (i < 0) emptyList() else items.drop(i + 1).filterIsInstance<UserItem>().map { it.text } + waiting }) }
    WithOverlays(scoped) { ChatColumn(connection, chat, now, composer, a, runElapsedSec) }
}

/** What an answer can open over everything: its code, a page, a picture. */
@Composable
internal fun WithOverlays(env: ReplyEnv, content: @Composable () -> Unit) {
    var overlay by remember { mutableStateOf<Overlay?>(null) }
    val opening = remember(env) { env.copy(openCode = { l, t -> overlay = Overlay.CodeFull(l, t) }, openArtifact = { t, h -> overlay = Overlay.Page(t, h) }, openPicture = { t, b -> overlay = Overlay.Picture(t, b) }) }
    CompositionLocalProvider(LocalReplyEnv provides opening) {
        content()
        when (val o = overlay) {
            is Overlay.CodeFull -> CodeFullScreen(o.lang, o.text) { overlay = null }
            is Overlay.Page -> ArtifactFullScreen(o.title, o.html) { overlay = null }
            is Overlay.Picture -> PictureFullScreen(o.title, o.bitmap) { overlay = null }
            null -> {}
        }
    }
}

sealed interface Overlay {
    data class CodeFull(val lang: String, val text: String) : Overlay
    data class Page(val title: String, val html: String) : Overlay
    data class Picture(val title: String, val bitmap: android.graphics.Bitmap) : Overlay
}

@Composable
private fun ChatColumn(connection: String?, chat: ChatState, now: Long, composer: ComposerState, a: ChatActions, runElapsedSec: Long?) {
    val c = Hearth.colors
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    var older by remember { mutableStateOf<Pair<UserItem, Int?>?>(null) }
    var olderAt by remember { mutableStateOf<String?>(null) }
    older?.let { (m, n) -> VersionsSheet(m, chat.transcript.rewinds, n, olderAt) { older = null; olderAt = null } }
    var steps by remember { mutableStateOf<StepsOpen?>(null) }
    // 1.13: every topic is its own chat. No history above, no "New" line, no "While you were away" line.
    // A saved copy (not attached) is drawn as one: nothing in it claims to be finished or still going.
    val stale = a.saved != null
    // 1.29: only a chat that changed engine has parts above it; they are folded rows that open to read.
    val parts = if (a.head != null && chat.historyTitles.size == chat.history.size) chat.history else emptyList()
    val partRows = remember(parts, chat.historyTitles, expanded) {
        if (parts.isEmpty()) emptyList() else ChatLogic.rows(Transcript(), null, expanded, parts, titles = chat.historyTitles).filter { it !is Row.Fresh && it !is Row.Away && it !is Row.MoreEarlier }
    }
    val split = partRows.size
    // The search looks into the folded parts too.
    val finding = remember(a.find != null) { FindState(open = a.find != null) }
    val search by rememberUpdatedState(finding)
    val inParts = remember(parts, chat.historyTitles, a.find != null) {
        if (a.find == null || parts.isEmpty()) emptyList() else ChatLogic.rows(Transcript(), null, ChatLogic.rows(Transcript(), null, emptySet(), parts, titles = chat.historyTitles).filterIsInstance<Row.Earlier>().map { it.key }.toSet(), parts, titles = chat.historyTitles)
    }
    val rows = remember(chat.transcript, expanded, chat.approvals, chat.liveMarks, composer.outbox, stale, partRows, a.questions, a.cards?.cards) {
        partRows + ChatLogic.rows(chat.transcript, null, expanded, emptyList(), AgainLogic.approvals(chat.approvals, chat.transcript.rewinds), null, chat.liveMarks, stale = stale, questions = a.questions).filter { (it !is Row.LiveCard || a.cards != null && !dev.dickey.hearth.feature.live.ChatCardsLogic.replaced(it.made, a.cards.cards)) && it !is Row.Fresh && it !is Row.Away && it !is Row.Earlier && it !is Row.MoreEarlier } +
            composer.outbox.mapIndexed { n, t -> Row.Queued(1000 + n, t) }
    }
    // Keys must be unique or Compose throws: two messages can share a key (same timestamp), so later ones get a suffix.
    val actions = remember(rows, chat.transcript.running, chat.transcript.subagentsLeft) { ChatLogic.actionsAt(rows, chat.transcript.running || chat.transcript.subagentsLeft > 0) }
    // A turn that ended without a word has no reply to stand under, least of all the one before.
    val ranAt = remember(rows, actions) { if (rows.drop(actions + 1).any { it is Row.Message && it.item is UserItem }) -1 else actions }
    val keys = remember(rows) { val seen = HashSet<String>(); rows.map { r -> if (seen.add(r.key)) r.key else { var n = 2; while (!seen.add("${r.key}#$n")) n++; "${r.key}#$n" } } }
    // Everything above the current conversation's "New" line is history: drawn muted.
    val freshIndex = -1
    Column(Modifier.fillMaxSize()) {
        if (a.find == null) ChatHeader(a.header.copy(running = chat.transcript.running && !stale))
        else {
            androidx.activity.compose.BackHandler(onBack = a.find.onClose)
            LaunchedEffect(chat.attached) { if (chat.attached) a.find.onLook() }
            // The earlier parts come by themselves when the chat opens; when they do not, that is said.
            var waited by remember { mutableStateOf(false) }
            LaunchedEffect(parts.isEmpty()) { waited = false; delay(10_000); waited = true }
            FindBar(finding, a.find, WholeChat.older(a.find.older, chat, parts = if (a.head == null) null else parts.size, online = connection == null, waited))
        }
        if (a.saved != null) dev.dickey.hearth.feature.shell.SavedCopyBar(a.saved, a.onReconnect) else OfflineBar(connection, a.onReconnect)
        if (chat.waiting) WaitingBanner()
        val list = rememberLazyListState()
        val tail = rows.lastOrNull().let { r -> (r as? Row.Message)?.item.let { (it as? AssistantItem)?.text?.length ?: 0 } }
        var opened by remember { mutableStateOf(false) }
        // True while the list sits at the bottom. Only a scroll (the person's or ours) changes it, so a resize (keyboard) does not unpin.
        var pinned by remember { mutableStateOf(true) }
        // True while our own follow-scroll moves the list, so it is not mistaken for the person scrolling away.
        var following by remember { mutableStateOf(false) }
        // The person is scrolling: it follows on only if they stay at the end (or within a line of it, while text grows under their finger).
        fun theirs() = list.isScrollInProgress && !following
        val near = with(androidx.compose.ui.platform.LocalDensity.current) { 24.dp.toPx() }
        LaunchedEffect(list) { snapshotFlow { if (theirs()) Glide.left(list) <= near else null }.collect { if (it != null) pinned = it && !search.holds } }
        val spaces = remember { dev.dickey.hearth.feature.live.CardSpaces(list) { pinned } }
        var openCard by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
        a.cards?.let { cards -> cards.cards[openCard]?.let { dev.dickey.hearth.feature.live.ChatCardSheet(it, cards, atEnd = !list.canScrollForward) { openCard = null } } }
        val calm = dev.dickey.hearth.reply.LocalReplyEnv.current.reduceMotion
        val sentKey = (rows.lastOrNull { it is Row.Message && it.item is UserItem && it.item.automation == null } as? Row.Message)?.item?.key
        // Reads the list's own item count, not `rows`: the effects below outlive the composition that created them, and a captured `rows` goes stale.
        suspend fun toBottom() { val n = list.layoutInfo.totalItemsCount; if (n > 0) { following = true; list.scrollToItem(n - 1, scrollOffset = 100_000); pinned = true; androidx.compose.runtime.withFrameNanos { }; following = false } }
        LaunchedEffect(rows.size, tail > 0, chat.attached) {
            if (rows.isEmpty()) return@LaunchedEffect
            if (!opened && (chat.attached || chat.transcript.items.isNotEmpty())) { val at = ChatLogic.openIndex(rows); list.scrollToItem(at); if (at == rows.size - 1) toBottom(); opened = true }
        }
        if (a.find != null) {
            FindIn(finding, remember(inParts, rows, split) { inParts + rows.drop(split) }, keys, list, live = remember(a.cards) { { t -> a.cards?.let { dev.dickey.hearth.feature.live.ChatCardsLogic.shown(t, it.cards) } ?: t } },
                fold = { key -> inParts.take(inParts.indexOfFirst { it.key == key }.coerceAtLeast(0)).lastOrNull { it is Row.Earlier }?.key }, onOpenFold = { expanded = expanded + it }, onHold = { pinned = false; opened = true })
            // Closed at the end of the chat, it follows on from there.
            androidx.compose.runtime.DisposableEffect(Unit) { onDispose { if (!pinned && Glide.left(list) <= near) pinned = true } }
        }
        // Show in chat: land on the message that made the item, tinted for a moment, and stay there.
        val focusEnv = dev.dickey.hearth.reply.LocalReplyEnv.current
        var tinted by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(focusEnv.focusEntry, rows, chat.attached) {
            val want = focusEnv.focusEntry ?: return@LaunchedEffect
            val at = when (val p = ChatLogic.place(want, rows, expanded, parts, chat.transcript.rewinds)) {
                is ChatLogic.Place.At -> p.row
                // Among the steps of some work: they open there, over the line they belong to.
                is ChatLogic.Place.Step -> { steps = StepsOpen(rows[p.row] as Row.Working, p.item); p.row }
                // Opened first; then the rows are others and this runs again.
                is ChatLogic.Place.Fold -> { expanded = expanded + p.key; return@LaunchedEffect }
                is ChatLogic.Place.Version -> { older = p.of to p.n; olderAt = want; focusEnv.focusDone(); return@LaunchedEffect }
                // Everything is here and it is not: the chat opens as always, and nothing jumps later.
                null -> { if (chat.attached && (a.head == null || parts.isNotEmpty())) focusEnv.focusDone(); return@LaunchedEffect }
            }
            pinned = false; opened = true
            list.scrollToItem(at); if (rows[at] !is Row.Working) tinted = keys[at]
            focusEnv.focusDone()
        }
        steps?.let { was ->
            val group = StepsLogic.follow(was.group, rows)
            // It is found again by what it held when it was last seen.
            LaunchedEffect(group) { if (group == null) steps = null else if (group != was.group) steps = steps?.let { it.next(group) } }
            val asks = rows.indexOfFirst { (it is Row.Approval && it.card.status == dev.dickey.hearth.model.ApprovalStatus.Pending) || it is Row.Ask }
            if (group != null) StepsSheet(was, group, now, waits = if (asks < 0) null else ({ steps = null; pinned = false; scope.launch { list.scrollToItem(asks) } }), onSendText = a.onSendText, speaking = a.speaking, onSpeak = a.onSpeak) { steps = null }
        }
        LaunchedEffect(tinted) { if (tinted != null) { delay(1600); tinted = null } }
        // While at the bottom, glide with the list's growing end (see [Glide]): starts when something grows, stops when the end is reached.
        LaunchedEffect(opened) {
            if (!opened) return@LaunchedEffect
            fun more() = pinned && list.canScrollForward && !theirs()
            snapshotFlow { more() }.collect {
                while (more()) {
                    if (Glide.far(list)) toBottom() else { following = true; try { Glide.run(list, calm) { pinned } } finally { following = false } }
                    androidx.compose.runtime.withFrameNanos { }
                }
            }
        }
        // Sending always lands at the bottom, even if the person had scrolled up.
        LaunchedEffect(sentKey) { if (opened && sentKey != null && sentKey.startsWith("u:local:")) { pinned = true; toBottom() } }
        // The keyboard (or a taller composer) changes the list's height: stay pinned to the bottom.
        LaunchedEffect(list) { snapshotFlow { list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset }.collect { if (opened && pinned) toBottom() } }
        // The keyboard itself: follow its inset every frame of the animation, so the last line never slips under it.
        val imeBottom = androidx.compose.foundation.layout.WindowInsets.Companion.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current)
        LaunchedEffect(imeBottom) { if (opened && pinned) toBottom() }
        val drawn = remember(a.cards, spaces) { a.cards?.let { dev.dickey.hearth.feature.live.ChatCardsHere(it.cards, it.loaded, it.connected, it.reading, spaces) { id -> openCard = id } } }
        Box(Modifier.weight(1f).fillMaxWidth().then(spaces.view)) {
            androidx.compose.runtime.CompositionLocalProvider(LocalStreamFresh provides opened, dev.dickey.hearth.feature.live.LocalChatCards provides drawn) { LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            items(rows.size, key = { keys[it] }) { i ->
                if (a.head != null && i == split) a.head.invoke()
                Box(Modifier.alpha(if (i < freshIndex) 0.55f else 1f).then(if (tinted == keys[i]) Modifier.background(c.accentMuted, RoundedCornerShape(12.dp)) else Modifier)) {
                androidx.compose.runtime.CompositionLocalProvider(LocalFindRow provides if (a.find == null) null else finding.row(keys[i])) { when (val r = rows[i]) {
                    is Row.Away -> AwayDivider()
                    is Row.Fresh -> FreshDivider(r.time)
                    is Row.Earlier -> EarlierRow(r.title, r.open) { expanded = if (r.key in expanded) expanded - r.key else expanded + r.key }
                    is Row.MoreEarlier -> EarlierRow("Show older topics", false, more = true) { a.onMoreEarlier() }
                    is Row.Live -> LiveDivider(r.minutes)
                    is Row.Note -> NoteLine(r.text)
                    is Row.Working -> WorkLine(r, { steps = it }, a.onSendText)
                    is Row.HomeChanged -> dev.dickey.hearth.feature.home.HomeChangedCard(r.change, if (a.canUndoHome(r.change)) ({ a.onUndoHome(r.change) }) else null)
                    is Row.LiveCard -> dev.dickey.hearth.feature.live.LooseCard(r.key, r.made)
                    is Row.Approval -> ApprovalCardView(r.card, { a.onApprove(r.card.id, true) }, { a.onApprove(r.card.id, false) }, { a.onAlways(r.card.id) })
                    is Row.Ask -> QuestionCardView(r.card, enabled = connection == null, onAnswer = { a.onAnswer(r.card, it) }, onWrite = a.onWrite)
                    is Row.Queued -> if (r.index >= ChatLogic.UNSENT_ROW) chat.transcript.unsent.firstOrNull { it.n == r.index - ChatLogic.UNSENT_ROW }.let { u -> UserBubble(UserItem("q", r.text, u?.images.orEmpty(), failed = true), onResend = { a.onResendUnsent(r.index - ChatLogic.UNSENT_ROW) }, onRemove = if (u?.kept != null) ({ a.onRemoveUnsent(r.index - ChatLogic.UNSENT_ROW) }) else null) } else if (r.index >= 1000) UserBubble(UserItem("q", r.text, failed = true), onResend = { a.onResendOutbox(r.index - 1000) }) else UserBubble(UserItem("q", r.text, queued = true))
                    is Row.Message -> when (val it = r.item) {
                        is UserItem -> if (it.automation != null) AutomationNote(it.automation) else {
                            val can = i >= split && a.onAgain != null && AgainLogic.can(it, a.can, connection == null && !stale, chat.transcript.running || chat.compactingSince != null)
                            UserBubble(it, onChange = if (can) ({ a.onAgain?.invoke(it, true) }) else null, onAgain = if (can) ({ a.onAgain?.invoke(it, false) }) else null,
                                onVersions = if (it.before in chat.transcript.rewinds) ({ older = it to null }) else null)
                        }
                        is AssistantItem -> AssistantBlock(it, a.onRetry, last = i == actions, canRetry = !chat.transcript.running, speaking = a.speaking == it.key, onSpeak = { a.onSpeak(it.key, a.cards?.let { x -> dev.dickey.hearth.feature.live.ChatCardsLogic.shown(it.text, x.cards) } ?: it.text) }, lastRun = if (i == ranAt) chat.lastRun else null, author = a.authors[it.key])
                        // Always among the steps of a [Row.Working].
                        is StepItem -> {}
                        is CompactItem -> CompactMarker(it)
                    }
                } }
                }
            }
            if (a.head != null && split == rows.size) item(key = "chat-head") { a.head.invoke() }
            } }
            // Over the empty list, so that what stands on it can be tapped.
            if (rows.isEmpty() && a.empty != null) a.empty.invoke()
            else if (rows.isEmpty() && chat.attached && a.head == null && !chat.transcript.running) NoMessages()
            if (!pinned && opened && rows.isNotEmpty()) Box(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp).clip(CircleShape).background(c.raised).border(1.dp, c.hairline, CircleShape)
                    .clickable(onClickLabel = "Jump to latest") { scope.launch { pinned = true; toBottom() } }.padding(horizontal = 16.dp, vertical = 8.dp),
            ) { Text("Jump to latest", style = HearthType.label, color = c.text) }
        }
        // A saved copy cannot say a run is live: no "Working" line, no Stop, until the chat is attached again.
        val running = chat.transcript.running && !stale
        var runStart by remember { mutableLongStateOf(now) }
        // Use the real clock, not `now`: it only ticks while a run is live, so it is frozen at the
        // previous run's end when a new run starts, and the timer would start from the last message.
        LaunchedEffect(running) { if (running) runStart = System.currentTimeMillis() }
        // One timer: it counts from when the run began (the controller keeps that across reconnects), not from when this screen saw it.
        val since = chat.compactingSince ?: chat.runSince ?: runStart
        val line = ChatLogic.composerLine(null, running, runElapsedSec ?: ((maxOf(now, runStart) - since) / 1000).coerceAtLeast(0), composer.notice, chat.compactingSince != null && !stale, composer.quiet, status = chat.runStatus?.line(), recording = ChatLogic.recordingLine(composer.recordings))
        // The limit line goes by itself once its reset time passes (checked each minute while it shows).
        var limitTick by remember { mutableLongStateOf(0L) }
        val limit = remember(chat.rateLimit, limitTick) { RateLimitLogic.line(chat.rateLimit) }
        LaunchedEffect(limit, limitTick) { if (limit != null) { delay(60_000); limitTick++ } }
        a.aboveComposer?.invoke()
        Composer(composer, line, offline = connection != null, a, chat.usage, running, chat.compactingSince != null, queued = chat.transcript.queueTexts().size, rateLimit = limit)
    }
}

@Composable
fun Composer(s: ComposerState, line: ComposerLine?, offline: Boolean, a: ChatActions, usage: ContextUsage? = null, running: Boolean = false, compacting: Boolean = false, queued: Int = 0, rateLimit: String? = null) {
    val c = Hearth.colors
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val dict = s.dict
    var tfv by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(s.text, androidx.compose.ui.text.TextRange(if (s.cursor < 0) s.text.length else s.cursor.coerceAtMost(s.text.length)))) }
    // Only move the cursor when the text was changed from outside (dictation, slash pick, clear), never on a keystroke:
    // re-applying a stale s.cursor after every key made typing come out backwards (1.7.0).
    var appliedSeq by remember { mutableStateOf(s.cursorSeq) }
    val sent = remember { ArrayDeque<String>() } // recent texts we emitted; a late echo of one is not an outside change
    LaunchedEffect(s.text, s.cursorSeq) {
        val newSeq = s.cursorSeq != appliedSeq
        appliedSeq = s.cursorSeq
        // Emptied from outside (sent): no echo is on its way any more, so the same words coming back (the server refused them) are an outside change.
        if (s.text.isEmpty() && tfv.text.isNotEmpty()) sent.clear()
        if (newSeq) tfv = androidx.compose.ui.text.input.TextFieldValue(s.text, androidx.compose.ui.text.TextRange(if (s.cursor < 0) s.text.length else s.cursor.coerceAtMost(s.text.length)))
        else if (tfv.text != s.text && (s.text.isEmpty() || s.text !in sent)) tfv = androidx.compose.ui.text.input.TextFieldValue(s.text, androidx.compose.ui.text.TextRange(s.text.length))
    }
    // Dictation: the keyboard goes down while listening. Tapping the words brings it back with the cursor where you tapped.
    LaunchedEffect(dict != null) {
        if (dict != null) { keyboard?.hide(); focusManager.clearFocus() }
        else if (s.edit) { runCatching { focus.requestFocus() }; keyboard?.show() }
    }
    var written by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(s.writeSeq) { if (s.writeSeq != written) { written = s.writeSeq; runCatching { focus.requestFocus() }; keyboard?.show() } }
    val hasContent = s.text.isNotBlank() || s.attachments.isNotEmpty() || s.files.isNotEmpty() || (dict?.hasWords == true)
    val micGrey = !s.dictationAvailable || offline || s.micDenied
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // 1.15: Claude's plan limit, only while it warns or refuses.
        if (rateLimit != null) RateLimitLine(rateLimit)
        if (line != null) ComposerLineRow(line, a, s.recordings?.count ?: 1)
        val suggestions = remember(s.text, s.commands) { SlashCommands.suggest(s.text, s.commands) }
        if (suggestions.isNotEmpty() && dict == null) SlashPopup(suggestions, { cmd ->
            when (val t = SlashCommands.tap(cmd)) { is SlashTap.Fill -> a.onText(t.text); is SlashTap.Run -> a.onRunCommand(t.command) }
        })
        if (s.attachments.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            s.attachments.forEachIndexed { i, img ->
                Box {
                    ImageThumb(img, Modifier.size(56.dp), radius = 6)
                    Box(Modifier.align(Alignment.TopEnd).size(22.dp).clip(CircleShape).background(c.scrim).clickable { a.onRemoveAttachment(i) }, contentAlignment = Alignment.Center) {
                        HIcon(HIcons.Close, "Remove photo", c.text, size = 14.dp)
                    }
                }
            }
        }
        s.files.forEach { f -> BoxFileRow(f, a) }
        a.side?.let { q ->
            Text(SideLogic.line(q), style = HearthType.label, color = if (q.running) c.textSecondary else c.accentText, modifier = Modifier.clickable(role = androidx.compose.ui.semantics.Role.Button) { a.onShowSide(q.id) }
                .heightIn(min = 48.dp).padding(horizontal = 12.dp).wrapContentHeight().semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        }
        // Issue #6: what the person sent while a run was busy. One quiet line with the way out; the bubbles stay in the transcript.
        // Cleared, the messages are in the box, and Undo stands where Clear stood until the box changes.
        if (queued > 0) QueueRow(ChatLogic.queueLine(queued), "Clear", a.onClearQueue)
        else if (s.tookBack?.stillIn(s) == true) QueueRow(TookBack.LINE, "Undo", a.onUndoClear)
        // Two rows in one rounded box. Row 1: the field, full width. Row 2: Plus and the context ring at the left, mic, wave and Send at the right.
        // Nothing here ever appears, leaves, moves or changes meaning.
        var sheet by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(c.surface)) {
            Box(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp), contentAlignment = Alignment.CenterStart) {
                if (dict != null) DictatedText(dict, a)
                else {
                    if (s.text.isEmpty()) Text("Message", style = HearthType.rowTitle, color = c.textMuted)
                    androidx.compose.foundation.text.BasicTextField(
                        tfv, { v -> val changed = v.text != tfv.text; tfv = v; if (changed) { sent.addLast(v.text); if (sent.size > 16) sent.removeFirst(); a.onText(v.text) } }, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText),
                        maxLines = 6, keyboardOptions = dev.dickey.hearth.ui.components.HKeyboard.text(), modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    )
                }
            }
            Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                AddButton(a)
                ContextRing(usage, compacting) { sheet = true }
                if (a.modelName != null) Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { ModelChip(a.modelName, a.onModel, a.modelFamily) } else Spacer(Modifier.weight(1f))
                val listening = dict != null && dict.status != dev.dickey.hearth.voice.SttModelLogic.WORKING
                Box(
                    Modifier.size(46.dp).padding(3.dp).clip(CircleShape).then(if (listening) Modifier.background(c.accentMuted) else Modifier)
                        .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = if (listening) "Stop dictation" else "Dictate") { a.onDictate(tfv.selection.start) },
                    contentAlignment = Alignment.Center,
                ) { HIcon(HIcons.Mic, if (listening) "Stop dictation" else "Dictate", if (listening) c.accentText else if (micGrey) c.textMuted else c.text) }
                ComposerButton(HIcons.Wave, "Live", if (offline || s.micDenied) c.textMuted else c.text, a.onVoiceMode)
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    val on = hasContent
                    val stopMode = running && !hasContent
                    Box(
                        Modifier.size(36.dp).clip(CircleShape).background(if (on || stopMode) c.accent else c.track).clickable(enabled = on || stopMode, role = androidx.compose.ui.semantics.Role.Button, onClickLabel = if (stopMode) "Stop" else "Send", onClick = if (stopMode) a.onStop else a.onSend),
                        contentAlignment = Alignment.Center,
                    ) { if (stopMode) HIcon(HIcons.Stop, "Stop", c.onAccent, size = 20.dp) else HIcon(HIcons.Send, "Send", if (on) c.onAccent else c.textMuted, size = 20.dp) }
                }
            }
        }
        if (sheet) ContextSheet(usage, canCompact = !offline && !running && !compacting, onCompact = { sheet = false; a.onCompact() }, onDismiss = { sheet = false }, model = a.modelName, modelFamily = a.modelFamily, onModel = { sheet = false; a.onModel() }, effort = a.effort, onEffort = { sheet = false; a.onEffort() })
    }
}

/** The model in a word, in the controls row. Tap to choose another. Shrinks and cuts with an ellipsis; never wider than the room it is given. */
@Composable
fun ModelChip(name: String, onClick: () -> Unit, family: dev.dickey.hearth.ui.components.ModelFamily = dev.dickey.hearth.ui.components.ModelFamily.Other) {
    val c = Hearth.colors
    Box(Modifier.heightIn(min = 40.dp), contentAlignment = Alignment.Center) {
        Row(Modifier.clip(RoundedCornerShape(14.dp)).background(c.track).clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Change model", onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            dev.dickey.hearth.ui.components.FamilyLogo(family, c.textSecondary, 14.dp)
            Text(name, style = HearthType.caption, color = c.textSecondary, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}

/** A small ring: how full the conversation's context is. Calm to 70 %, amber to 90 %, red above. Grey with no data; sweeps while compacting. Always there. */
@Composable
fun ContextRing(usage: ContextUsage?, compacting: Boolean, onClick: () -> Unit) {
    val c = Hearth.colors
    val level = ChatLogic.ringLevel(usage)
    val color = when (level) { ChatLogic.Ring.Red -> c.error; ChatLogic.Ring.Amber -> c.warning; ChatLogic.Ring.Calm -> c.textSecondary; ChatLogic.Ring.None -> c.textMuted }
    val sweep = if (compacting) androidx.compose.animation.core.rememberInfiniteTransition(label = "ring").animateFloat(0f, 360f, androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(1100, easing = androidx.compose.animation.core.LinearEasing)), label = "sweep").value else 0f
    val desc = if (compacting) "Context, compacting" else "Context: " + ChatLogic.usageLine(usage)
    Box(Modifier.size(40.dp).clip(CircleShape).clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Context details", onClick = onClick).semantics { contentDescription = desc }, contentAlignment = Alignment.Center) {
        androidx.compose.foundation.Canvas(Modifier.size(20.dp)) {
            val w = 2.5.dp.toPx(); val inset = w / 2
            val arc = androidx.compose.ui.geometry.Size(size.width - w, size.height - w); val tl = androidx.compose.ui.geometry.Offset(inset, inset)
            drawArc(c.track, 0f, 360f, false, tl, arc, style = androidx.compose.ui.graphics.drawscope.Stroke(w))
            if (compacting) drawArc(c.textSecondary, sweep - 90f, 100f, false, tl, arc, style = androidx.compose.ui.graphics.drawscope.Stroke(w, cap = androidx.compose.ui.graphics.StrokeCap.Round))
            else usage?.percent?.let { p -> drawArc(color, -90f, (p.coerceIn(0.0, 100.0) * 3.6).toFloat().coerceAtLeast(6f), false, tl, arc, style = androidx.compose.ui.graphics.drawscope.Stroke(w, cap = androidx.compose.ui.graphics.StrokeCap.Round)) }
        }
    }
}

@Composable
fun ContextSheet(usage: ContextUsage?, canCompact: Boolean, onCompact: () -> Unit, onDismiss: () -> Unit, now: Long = System.currentTimeMillis(), model: String? = null, onModel: () -> Unit = {}, modelFamily: dev.dickey.hearth.ui.components.ModelFamily = dev.dickey.hearth.ui.components.ModelFamily.Other, effort: String? = null, onEffort: () -> Unit = {}) {
    val c = Hearth.colors
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { focusManager.clearFocus(); keyboard?.hide() }   // 1.13.1: no keyboard over the sheet
    HSheet(onDismiss) {
        ContextCard(usage, canCompact, onCompact, now, Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp), model, onModel, modelFamily, effort, onEffort)
    }
}

/** Data only: the meter with a tick where it compacts by itself, the numbers, what fills it, when it last compacted, and the button. */
@Composable
fun ContextCard(usage: ContextUsage?, canCompact: Boolean, onCompact: () -> Unit, now: Long, modifier: Modifier = Modifier, model: String? = null, onModel: () -> Unit = {}, modelFamily: dev.dickey.hearth.ui.components.ModelFamily = dev.dickey.hearth.ui.components.ModelFamily.Other, effort: String? = null, onEffort: () -> Unit = {}) {
    val c = Hearth.colors
    val pct = (usage?.percent ?: 0.0).coerceIn(0.0, 100.0).toFloat()
    val color = when (ChatLogic.ringLevel(usage)) { ChatLogic.Ring.Red -> c.error; ChatLogic.Ring.Amber -> c.warning; else -> c.accentText }
    val tick = (usage?.autoCompactPct ?: 80).coerceIn(1, 99)
    Column(modifier.fillMaxWidth().groupPart(first = true, last = true).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (model != null) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Change model", onClick = onModel), verticalAlignment = Alignment.CenterVertically) {
            Text("Model", style = HearthType.body, color = c.textSecondary, modifier = Modifier.weight(1f))
            if (model != null) dev.dickey.hearth.ui.components.FamilyLogo(modelFamily, c.accentText, 16.dp, Modifier.padding(end = 6.dp))
            Text(model, style = HearthType.body, color = c.accentText, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(2f, fill = false))
            Box(Modifier.padding(start = 4.dp)) { Chevron() }
        }
        // How hard the model thinks, one tap away: the same sheet /effort opens.
        if (effort != null) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Change effort", onClick = onEffort), verticalAlignment = Alignment.CenterVertically) {
            Text("Effort", style = HearthType.body, color = c.textSecondary, modifier = Modifier.weight(1f))
            Text(effort, style = HearthType.body, color = c.accentText, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(2f, fill = false))
            Box(Modifier.padding(start = 4.dp)) { Chevron() }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
                androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                    val w = 10.dp.toPx(); val d = size.minDimension - w; val tl = androidx.compose.ui.geometry.Offset(w / 2, w / 2); val sz = androidx.compose.ui.geometry.Size(d, d)
                    drawArc(c.track, 0f, 360f, false, tl, sz, style = androidx.compose.ui.graphics.drawscope.Stroke(w))
                    if (usage?.percent != null) drawArc(color, -90f, 360f * pct / 100f, false, tl, sz, style = androidx.compose.ui.graphics.drawscope.Stroke(w, cap = androidx.compose.ui.graphics.StrokeCap.Round))
                    val a = Math.toRadians(-90.0 + 360.0 * tick / 100.0); val r = d / 2; val cx = size.width / 2; val cy = size.height / 2
                    drawLine(c.text, androidx.compose.ui.geometry.Offset(cx + ((r - w * 0.7f) * Math.cos(a)).toFloat(), cy + ((r - w * 0.7f) * Math.sin(a)).toFloat()), androidx.compose.ui.geometry.Offset(cx + ((r + w * 0.7f) * Math.cos(a)).toFloat(), cy + ((r + w * 0.7f) * Math.sin(a)).toFloat()), 2.dp.toPx())
                }
                Text(if (usage?.percent != null) "%.0f%%".format(usage.percent) else "—", style = HearthType.title, color = c.text)
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(ChatLogic.tokensLine(usage), style = HearthType.rowTitle, color = c.text)
                Text("auto-compacts at $tick%", style = HearthType.caption, color = c.textMuted)
            }
        }
        val parts = usage?.breakdown?.filter { it.second > 0 }.orEmpty()
        if (parts.isNotEmpty()) {
            val bar = ChatLogic.barSegments(parts, usage?.maxTokens)
            val tones = listOf(c.accentText, c.textSecondary, c.info, c.textMuted, c.accentText.copy(alpha = 0.5f), c.info.copy(alpha = 0.5f))
            fun toneOf(kind: String) = tones[(listOf("system", "tools", "summary", "messages", "toolResults", "images").indexOf(kind)).coerceAtLeast(0)]
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(c.track)) {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        bar.parts.forEach { (k, f) -> Box(Modifier.weight(f.coerceAtLeast(0.0001f)).fillMaxHeight().background(toneOf(k))) }
                        if (bar.free > 0f) Box(Modifier.weight(bar.free).fillMaxHeight())
                    }
                    // Where it compacts by itself, on a bar that is the whole window.
                    if (bar.freeTokens != null) Box(Modifier.fillMaxWidth(tick / 100f).fillMaxHeight(), contentAlignment = Alignment.CenterEnd) { Box(Modifier.size(width = 2.dp, height = 10.dp).background(c.text)) }
                }
                @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    parts.forEach { (k, n) ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(toneOf(k)))
                            Text(ChatLogic.kindLabel(k) + " " + ChatLogic.shortTokens(n), style = HearthType.caption, color = c.textSecondary)
                        }
                    }
                    if (bar.freeTokens != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(c.track))
                        Text("Free " + ChatLogic.shortTokens(bar.freeTokens), style = HearthType.caption, color = c.textSecondary)
                    }
                }
            }
        }
        Text("Last compacted: " + (usage?.compactedAt?.let { ChatLogic.agoLine(now - it) } ?: "Never"), style = HearthType.body, color = c.textSecondary)
        Box(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(if (canCompact) c.accent else c.track)
                .clickable(enabled = canCompact, role = androidx.compose.ui.semantics.Role.Button, onClick = onCompact),
            contentAlignment = Alignment.Center,
        ) { Text("Compact now", style = HearthType.label, color = if (canCompact) c.onAccent else c.textMuted) }
    }
}

@Composable
private fun ComposerButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    Box(Modifier.size(46.dp).padding(3.dp).clip(CircleShape).clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick), contentAlignment = Alignment.Center) { HIcon(icon, label, tint) }
}

@Composable
private fun QueueRow(line: String, action: String, onAction: () -> Unit) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(line, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.weight(1f).semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        Text(action, style = HearthType.label, color = c.accentText, modifier = Modifier.clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onAction).heightIn(min = 48.dp).padding(horizontal = 8.dp).wrapContentHeight(Alignment.CenterVertically))
    }
}

/** The one line above the field: Working · 13 s · Stop, Offline, or a notice (the microphone is off · Open settings). */
@Composable
private fun ComposerLineRow(line: ComposerLine, a: ChatActions, recordings: Int) {
    val c = Hearth.colors
    var asking by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (line.kind) { LineKind.Run -> dev.dickey.hearth.ui.components.RunDot(); LineKind.Offline -> dev.dickey.hearth.ui.components.Dot(c.warning); else -> {} }
        if (line.kind == LineKind.Run) RunText(line.text, a.speed, Modifier.weight(1f))
        else Text(line.text, style = HearthType.body, color = if (line.kind == LineKind.Error || line.kind == LineKind.Recording) c.error else c.textSecondary, modifier = Modifier.weight(1f), maxLines = if (line.kind == LineKind.Recording) 4 else 2)
        if (line.action != null) dev.dickey.hearth.ui.components.PillButton(line.action, { when (line.kind) { LineKind.Run -> a.onStop(); LineKind.Recording -> a.onRetryRecording(); else -> a.onOpenMicSettings() } }, quiet = true)
        if (line.kind == LineKind.Recording) dev.dickey.hearth.ui.components.PillButton("Delete\u2026", { asking = true }, quiet = true)
    }
    if (asking && line.kind == LineKind.Recording) dev.dickey.hearth.feature.shell.AskSheet(dev.dickey.hearth.ui.components.Asks.recording(recordings), { asking = false; a.onDropRecording() }) { asking = false }
}

/** The line of a run, with how fast the model writes while it does. It asks for the number itself, so nothing else is drawn again for it. */
@Composable
private fun RunText(line: String, speed: () -> Int?, modifier: Modifier) {
    val ask by androidx.compose.runtime.rememberUpdatedState(speed)
    var now by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) { while (true) { now = ask(); delay(500) } }
    val style = HearthType.body.copy(fontFeatureSettings = "tnum")
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    androidx.compose.foundation.layout.BoxWithConstraints(modifier) {
        val n = now
        val text = if (n == null) line else {
            // Measured with room for three digits, so that the shape of the line does not depend on the number.
            val fits = remember(line, n > 999, constraints.maxWidth, androidx.compose.ui.platform.LocalDensity.current) {
                ChatLogic.speedLines(line, if (n > 999) 8888 else 888).indexOfFirst { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width <= constraints.maxWidth }
            }
            ChatLogic.speedLines(line, n).getOrElse(fits) { line }
        }
        Text(text, style = style, color = Hearth.colors.textSecondary, maxLines = if (n == null) 2 else 1)
    }
}

/** What is being dictated: your words, then the grey words still settling, and a line under them that moves with your voice. Tap to stop and edit. */
@Composable
private fun DictatedText(d: DictView, a: ChatActions) {
    val c = Hearth.colors
    var layout by remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
    val text = remember(d.text, d.settledEnd) {
        androidx.compose.ui.text.buildAnnotatedString {
            append(d.text)
            if (d.settledEnd < d.spokenEnd) addStyle(androidx.compose.ui.text.SpanStyle(color = c.textMuted), d.settledEnd, d.spokenEnd)
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (d.text.isEmpty()) Text(d.status, style = HearthType.rowTitle, color = c.textMuted)
        else Text(
            text, style = HearthType.rowTitle, color = c.text, onTextLayout = { layout = it },
            modifier = Modifier.fillMaxWidth().pointerInput(d.text) { detectTapGestures { p -> a.onEditDictation(layout?.getOffsetForPosition(p) ?: d.text.length) } },
        )
        if (d.text.isNotEmpty() && d.status != "Listening") Text(d.status, style = HearthType.caption, color = c.textMuted)
        val k by androidx.compose.animation.core.animateFloatAsState((0.12f + d.level * 6f).coerceIn(0.12f, 1f), label = "level")
        Box(Modifier.fillMaxWidth().height(2.dp).background(c.track)) { Box(Modifier.fillMaxWidth(k).height(2.dp).background(c.accent)) }
    }
}


/** The first message of a new chat, waiting for its session. */
/** [id]: the id of the copy already written down for the new chat, when there is one. */
data class PendingFirst(val text: String, val images: List<ImageData> = emptyList(), val id: String? = null)

/** An open chat that is empty on the server. A chat just made is that for a moment, so it is said a little later. */
@Composable
private fun NoMessages() {
    var late by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(600); late = true }
    if (late) dev.dickey.hearth.ui.components.StateBlock("No messages yet")
}
