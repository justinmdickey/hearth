package dev.dickey.hearth.feature.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.chat.UiBlock
import dev.dickey.hearth.feature.chat.UiGuard
import dev.dickey.hearth.feature.chat.UiView
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.feature.shell.SheetItem
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** The live cards of the open chat, and what can be done with one. [reading]: being read because the person asked. */
data class ChatCardsUi(
    val cards: Map<String, ChatCard> = emptyMap(), val loaded: Boolean = true, val connected: Boolean = true, val reading: Set<String> = emptySet(),
    val onRefresh: (String) -> Unit = {}, val onSwitch: (String, Boolean) -> Unit = { _, _ -> }, val onKeep: (id: String, page: Boolean, atEnd: Boolean) -> Unit = { _, _, _ -> }, val onLiveCards: () -> Unit = {},
)

/** What the answers in the list draw their live cards from. */
class ChatCardsHere(val cards: Map<String, ChatCard>, val loaded: Boolean, val connected: Boolean, val reading: Set<String>, val spaces: CardSpaces, val onOpen: (String) -> Unit)

/** Only around the chat itself: an older version, a side question or a sheet of steps shows a block as it was written. */
val LocalChatCards = compositionLocalOf<ChatCardsHere?> { null }

/** The room one card has. [held] never gets less while the chat is open and the width stays. */
internal class CardSpace {
    var held = 0
    var wide: Any? = null
    /** Read by the measuring: [held] is another one. */
    var turn by mutableIntStateOf(0)
    /** What it would need. */
    var want by mutableIntStateOf(0)
    var at: LayoutCoordinates? = null
}

/** The room of the cards in [list], by where they stand. Kept beside the list, so that scrolling a card out and in changes nothing. */
class CardSpaces(internal val list: LazyListState, internal val pinned: () -> Boolean) {
    private val all = HashMap<String, CardSpace>()
    internal fun of(key: String) = all.getOrPut(key) { CardSpace() }
    private var around: LayoutCoordinates? = null
    val view: Modifier = Modifier.onPlaced { around = it }

    /**
     * More room for one card. At the end of the chat, and for a card whose top is over the edge, what stands under it stays where it is;
     * else what stands over it. Neither is a scroll that anybody sees. False: not now, a finger is on the list.
     */
    internal fun give(s: CardSpace, want: Int): Boolean {
        val by = want - s.held
        if (by <= 0) return true
        val top = s.at?.takeIf { it.isAttached }?.let { a -> around?.takeIf { it.isAttached }?.let { a.positionInRoot().y - it.positionInRoot().y } }
        val moving = list.isScrollInProgress
        val over = top != null && top < 0f
        if (moving && over && !pinned()) return false
        val stay = !moving && top != null && (over || !list.canScrollForward)
        Snapshot.withMutableSnapshot {
            s.held = want; s.turn++
            if (stay) list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset + by)
        }
        return true
    }
}

/** [content] in the room that was there before: values that come later never push what stands around them. */
@Composable
private fun Held(key: String, spaces: CardSpaces, content: @Composable () -> Unit) {
    val s = remember(key, spaces) { spaces.of(key) }
    // Coming into the list it takes what it needs: nothing around it is on screen yet.
    val fresh = remember(s) { booleanArrayOf(true) }
    LaunchedEffect(s) { snapshotFlow { s.want to spaces.list.isScrollInProgress }.collect { (want, _) -> spaces.give(s, want) } }
    Layout(content, Modifier.fillMaxWidth().testTag("chat-card").onGloballyPositioned { s.at = it }) { parts, room ->
        s.turn
        val p = parts.map { it.measure(room.copy(minHeight = 0)) }
        val needs = p.maxOfOrNull { it.height } ?: 0
        val wide = Triple(room.maxWidth, density, fontScale)
        if (wide != s.wide) { s.wide = wide; s.held = needs } else if (fresh[0]) s.held = maxOf(s.held, needs)
        fresh[0] = false
        if (s.want != needs) s.want = needs
        val cut = needs > s.held
        layout(p.maxOfOrNull { it.width } ?: 0, s.held) { p.forEach { if (cut) it.placeWithLayer(0, 0) { clip = true } else it.place(0, 0) } }
    }
}

/** A `ui` block of an answer: the live card it names, if this chat has it, else the block as it was written. */
@Composable
fun ChatCardSlot(b: UiBlock) {
    val here = LocalChatCards.current
    val id = remember(b) { ChatCardsLogic.idOf(b) }
    if (here == null || id == null || LocalReplyEnv.current.readOnly) { UiView(b); return }
    Held(LocalMsg.current.key + "/" + b.index + "/" + id, here.spaces) { val card = drawable(here.cards[id]); if (card == null) UiView(b) else LiveInChat(card, b.index, here) }
}

/** One the assistant made and did not put into its answer, under the work that made it. */
@Composable
internal fun LooseCard(key: String, made: MadeCard) {
    val here = LocalChatCards.current ?: return
    val c = Hearth.colors
    Held(key, here.spaces) {
        val card = drawable(here.cards[made.id])
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val title = card?.title?.ifEmpty { null } ?: made.title.ifEmpty { "Live card" }
            Text(title, style = HearthType.rowTitle.copy(fontWeight = FontWeight.SemiBold), color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
            if (card != null) LiveInChat(card, LOOSE, here) else if (here.loaded) Text(ChatCardsLogic.GONE, style = HearthType.caption, color = c.textMuted)
        }
    }
}
private const val LOOSE = 1000

/** Null for one that took the app down before (see [UiGuard]): then the written block. */
@Composable
private fun drawable(card: ChatCard?): ChatCard? {
    val ctx = LocalContext.current
    return if (card == null || remember(card.ui) { UiGuard.blocked(ctx, UiGuard.key(card.ui)) }) null else card
}

@Composable
private fun LiveInChat(card: ChatCard, index: Int, here: ChatCardsHere) = Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    UiView(remember(card.ui, index) { card.ui.copy(index = index) })
    if (card.live != null) LiveFoot(
        if (card.id in here.reading) LiveLine(LiveLogic.REFRESHING, false) else ChatCardsLogic.line(card.live, rememberNow(), here.connected),
        { here.onOpen(card.id) }, oneLine = true,
    )
}

/** What can be done with a live card of the chat, from its line. [atEnd]: the end of the chat is on screen. */
@Composable
fun ChatCardSheet(card: ChatCard, a: ChatCardsUi, atEnd: Boolean, onDismiss: () -> Unit) = HSheet(onDismiss) { ChatCardMenu(card, a, atEnd, onDismiss) }

@Composable
fun ChatCardMenu(card: ChatCard, a: ChatCardsUi, atEnd: Boolean = false, onDismiss: () -> Unit) {
    val live = card.live ?: return
    val off = live.state == LiveState.Off; val rests = LiveLogic.rests(live)
    fun go(f: () -> Unit): () -> Unit = { onDismiss(); f() }
    LiveMenu(card.title, if (off || rests) null else go { a.onRefresh(card.id) }, why = LiveLogic.why(live), more = {
        if (off) SheetItem(HIcons.Retry, ChatCardsLogic.SWITCH_ON, go { a.onSwitch(card.id, true) })
        if (card.home && !rests) SheetItem(HIcons.Home, ChatCardsLogic.KEEP_HOME, go { a.onKeep(card.id, false, atEnd) })
        if (card.page && !rests) SheetItem(HIcons.Pin, ChatCardsLogic.KEEP_PAGE, go { a.onKeep(card.id, true, atEnd) })
        if (!off && !rests) SheetItem(HIcons.Stop, ChatCardsLogic.SWITCH_OFF, go { a.onSwitch(card.id, false) })
    }, onList = go(a.onLiveCards))
}
