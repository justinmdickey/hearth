package dev.dickey.hearth.feature.sealed

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.dickey.hearth.feature.chat.FullScreen
import dev.dickey.hearth.feature.chat.LinkAskDialog
import dev.dickey.hearth.feature.chat.LocalStill
import dev.dickey.hearth.feature.chat.MdBlock
import dev.dickey.hearth.net.artifactId
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.reply.PrefsBlockStore
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthColors
import dev.dickey.hearth.ui.theme.HearthType
import kotlin.math.abs

object SealedText {
    const val STOPPED = "This view stopped"
    const val REFUSED = "Can't show this here"
    const val AGAIN = "Try again"
    const val OPEN = "Open"
    const val WORDS = "Put this in the message box?"
}

/** The pages of the chat on screen. They go when it goes; what they kept is written down. */
@Composable
fun rememberSealedPool(say: (String) -> Unit): SealedPool {
    val ctx = LocalContext.current
    val put = androidx.compose.runtime.rememberUpdatedState(say)
    val pool = remember(ctx) {
        val frame = runCatching { ctx.assets.open("sealed/frame.json").use { it.readBytes().decodeToString() } }.getOrNull()?.let(PageFrame::read)
        SealedPool(ctx, frame, PageMemory(PrefsBlockStore(ctx)), say = { put.value(it) })
    }
    DisposableEffect(pool) { onDispose { pool.close() } }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { pool.resumed(true) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { pool.resumed(false) }
    pool.open?.let { big -> FullScreen(big.title, pool::shrink) { PageView(pool, big, Modifier.fillMaxSize().padding(horizontal = 14.dp)) } }
    return pool
}

private fun slotKey(msg: String, idx: Int) = "$msg#$idx"

/** True when [b] is a piece of HTML the chat draws itself. Without the switch nothing is. */
@Composable
fun drawnInside(b: MdBlock, idx: Int): Boolean {
    val env = LocalReplyEnv.current
    val pool = env.sealed ?: return false
    val msg = LocalMsg.current
    if (LocalStill.current) return false
    val piece = remember(b) { when (b) { is MdBlock.Artifact -> Sealed.draws(b.html); is MdBlock.Code -> b.lang.equals("artifact", ignoreCase = true) && Sealed.drawsDraft(b.text); else -> false } }
    if (!piece) return false
    if (b is MdBlock.Artifact && env.session != null && msg.entryId != null && env.artifactGone(artifactId(env.session, msg.entryId, b.index))) return false
    return remember(pool, msg.key, idx) { pool.others(msg.key, slotKey(msg.key, idx)) < Sealed.PER_REPLY }
}

@Composable
fun SealedDraft(text: String, idx: Int) = Page("", text, true, idx, null)

@Composable
fun SealedReply(b: MdBlock.Artifact, idx: Int) = Page(b.title, b.html, false, idx, b.index)

@Composable
private fun Page(title: String, html: String, draft: Boolean, idx: Int, n: Int?) {
    val env = LocalReplyEnv.current
    val msg = LocalMsg.current
    val pool = env.sealed ?: return
    val c = Hearth.colors
    val font = LocalDensity.current.fontScale
    val key = slotKey(msg.key, idx)
    val id = if (n != null && env.session != null && msg.entryId != null) artifactId(env.session, msg.entryId, n) else "${env.session.orEmpty()}/$key"
    val look = remember(c, env.reduceMotion, font) { PageLook(pageTheme(c), c.background.toArgb(), env.reduceMotion, font) }
    val slot = remember(pool, key) { pool.slot(key) }
    LaunchedEffect(slot, title, html, draft, id, look) { pool.show(slot, title, html, draft, id, look) }
    Column(Modifier.fillMaxWidth()) {
        PageView(pool, slot, Modifier.fillMaxWidth(), title.ifBlank { "Page" }, html)
        if (slot.cut && slot.phase == SlotPhase.Ready && !draft) PillButton(SealedText.OPEN, { pool.enlarge(slot) }, Modifier.semantics { contentDescription = "Open $title" }, quiet = true)
    }
}

/** One page, in whatever state it is. */
@Composable
internal fun PageView(pool: SealedPool, slot: PageSlot, modifier: Modifier, title: String = slot.title, html: String = slot.html) {
    if (slot.phase == SlotPhase.Stopped || slot.phase == SlotPhase.Refused) {
        PageStopped(if (slot.phase == SlotPhase.Stopped) SealedText.STOPPED else SealedText.REFUSED, html, onAgain = if (slot.phase == SlotPhase.Stopped) ({ pool.again(slot) }) else null, modifier = if (slot.full) modifier.verticalScroll(rememberScrollState()) else modifier)
        return
    }
    val screen = LocalView.current
    val box = if (slot.full) modifier else modifier.height((slot.height ?: PLACEHOLDER).dp)
    DisposableEffect(pool, slot) { onDispose { pool.place(slot, false) } }
    Box(
        box.clipToBounds().onGloballyPositioned { at ->
            val seen: Rect = at.boundsInWindow()
            val middle = screen.rootView.height / 2f
            pool.place(slot, seen.height > 0f && seen.width > 0f, if (seen.top <= middle && seen.bottom >= middle) 0 else minOf(abs(seen.top - middle), abs(seen.bottom - middle)).toInt())
        },
    ) {
        val still = slot.picture
        when {
            slot.live -> LivePage(pool, slot, title)
            still != null -> Image(
                remember(still) { still.asImageBitmap() }, title, contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize().clickable(interactionSource = null, indication = null, onClickLabel = "Use") { pool.touched(slot) },
            )
        }
        if (slot.phase != SlotPhase.Ready && still == null) PageLines(Modifier.fillMaxSize().background(Hearth.colors.background))
    }
    val uri = LocalUriHandler.current
    when (val w = slot.wish) {
        is Wish.Link -> LinkAskDialog(w.url, onOpen = { pool.answer(slot, true); runCatching { uri.openUri(w.url) } }, onCancel = { pool.answer(slot, false) })
        is Wish.Words -> Dialog(onDismissRequest = { pool.answer(slot, false) }) { WordsCard(w.text, { pool.answer(slot, true) }, { pool.answer(slot, false) }) }
        null -> {}
    }
}

@Composable
private fun LivePage(pool: SealedPool, slot: PageSlot, title: String) = key(slot) {
    val held = remember { arrayOfNulls<PageHost>(1) }
    AndroidView(
        factory = { ctx -> PageHost(ctx).also { it.slot = slot; it.pool = pool; held[0] = it; pool.attach(slot, it) } },
        update = { it.contentDescription = title },
        onRelease = { pool.detach(slot, it) },
        modifier = Modifier.fillMaxSize().pointerInput(slot) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                do {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    e.changes.firstOrNull { it.id == down.id }?.let { p -> (p.position - down.position).let { held[0]?.dragged(it.x, it.y) } }
                } while (e.changes.any { it.pressed })
            }
        },
    )
}

private const val PLACEHOLDER = 120

/** Three soft lines where a page will be, like the ones the page draws itself. */
@Composable
internal fun PageLines(modifier: Modifier = Modifier) {
    val c = Hearth.colors
    Column(modifier.clip(RoundedCornerShape(14.dp)).background(c.raised).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (part in listOf(1f, 0.72f, 0.44f)) Spacer(Modifier.fillMaxWidth(part).height(12.dp).clip(RoundedCornerShape(6.dp)).background(c.track))
    }
}

/** A page that is not there: one line why, its words, and a way to start it again. */
@Composable
internal fun PageStopped(line: String, html: String, onAgain: (() -> Unit)?, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    val words = remember(html) { PageWords.of(html) }
    Column(modifier.clip(RoundedCornerShape(14.dp)).background(c.raised).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(line, style = HearthType.caption, color = c.textSecondary)
        if (words.isNotEmpty()) Text(words, style = HearthType.body, color = c.text)
        if (onAgain != null) PillButton(SealedText.AGAIN, onAgain, quiet = true)
    }
}

@Composable
internal fun WordsCard(text: String, onYes: () -> Unit, onNo: () -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.raised).padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(SealedText.WORDS, style = HearthType.label, color = c.textSecondary)
        Text(text, style = HearthType.body, color = c.text, modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
            TextAction("Cancel", onNo, color = c.textSecondary)
            TextAction("Put it in", onYes)
        }
    }
}

/** Hearth's colors for a page, as the frame names them. */
fun pageTheme(c: HearthColors): PageTheme {
    fun hex(x: Color) = "#%06X".format(java.util.Locale.ROOT, x.toArgb() and 0xFFFFFF)
    return PageTheme(c.isDark, mapOf(
        "bg" to hex(c.background), "surface" to hex(c.surface), "raised" to hex(c.raised), "text" to hex(c.text), "muted" to hex(c.textMuted), "accent" to hex(c.accentText),
        "good" to hex(c.success), "warn" to hex(c.warning), "bad" to hex(c.error), "line" to hex(c.track),
    ))
}
