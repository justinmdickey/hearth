package dev.dickey.hearth.feature.chat

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.ui.components.Dot
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.components.RunDot
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthColors
import dev.dickey.hearth.ui.theme.HearthType

object Images {
    /** Decode a base64 image to a small bitmap for display. */
    fun decode(img: ImageData, maxPx: Int = 640): androidx.compose.ui.graphics.ImageBitmap? = try {
        val bytes = Base64.decode(img.base64, Base64.DEFAULT)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var s = 1; while (o.outWidth / (s * 2) >= maxPx) s *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })?.asImageBitmap()
    } catch (_: Throwable) { null }
}

@Composable
fun ImageThumb(img: ImageData, modifier: Modifier = Modifier, radius: Int = 8) {
    val c = Hearth.colors
    val bmp = remember(img.base64.length, img.base64.take(64)) { Images.decode(img) }
    Box(modifier.clip(RoundedCornerShape(radius.dp)).background(c.raised)) {
        if (bmp != null) Image(bmp, "Photo", Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        else HIcon(HIcons.Image, "Photo", c.textMuted, modifier = Modifier.align(Alignment.Center))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun UserBubble(item: UserItem, onResend: (() -> Unit)? = null, onRemove: (() -> Unit)? = null) {
    val c = Hearth.colors
    var menu by remember { mutableStateOf(false) }
    val clip = LocalClipboardManager.current
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Box {
            Column(
                Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp)).background(c.surface)
                    .combinedClickable(onClick = {}, onLongClick = { menu = true }).padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item.images.forEach { ImageThumb(it, Modifier.size(width = 220.dp, height = 165.dp)) }
                val shown = Blocks18.splitFormAnswer(item.text)?.first ?: Ui18.splitChoiceAnswer(item.text)?.first ?: item.text
                // The person's own words are not Markdown, but an address in them is still a link.
                if (shown.isNotEmpty()) LinkText(remember(shown, c) { spansToAnnotated(Links.plain(shown), c) }, style = HearthType.rowTitle, color = c.text)
            }
            DropdownMenu(menu, { menu = false }, containerColor = c.raised) {
                DropdownMenuItem(text = { Text("Copy", style = HearthType.rowTitle, color = c.text) }, onClick = { clip.setText(AnnotatedString(item.text)); menu = false })
            }
        }
        if (item.queued) Text("Queued", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(top = 4.dp, end = 4.dp))
        if (item.failed) Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Not sent", style = HearthType.caption, color = c.error)
            if (onResend != null) TextAction("Retry", onResend)
            // Only where nobody can know whether the server took it: the person may also let it go.
            if (onRemove != null) TextAction("Remove", onRemove)
        }
    }
}

@Composable
fun StreamCaret() {
    val c = Hearth.colors
    val t = rememberInfiniteTransition(label = "caret")
    val a by t.animateFloat(1f, 0f, infiniteRepeatable(tween(500), RepeatMode.Reverse), label = "blink")
    Box(Modifier.padding(start = 2.dp).size(width = 8.dp, height = 18.dp).alpha(a).background(c.accentText))
}

fun spansToAnnotated(spans: List<Span>, c: HearthColors): AnnotatedString = buildAnnotatedString {
    spans.forEach { s ->
        val style = SpanStyle(
            fontWeight = if (s.bold) FontWeight.SemiBold else null,
            fontStyle = if (s.italic) FontStyle.Italic else null,
            fontFamily = if (s.code) FontFamily.Monospace else null,
            background = if (s.code) c.surface else androidx.compose.ui.graphics.Color.Unspecified,
        )
        val body: AnnotatedString.Builder.() -> Unit = {
            withStyle(if (s.math != null) style.copy(fontStyle = FontStyle.Italic, fontFamily = FontFamily.Serif) else style) { append(if (s.math != null) dev.dickey.hearth.reply.TexInline.of(s.math) else s.text) }
        }
        // A real link, not just link colours: a tap opens it and TalkBack calls it a link. Only addresses Links.safe lets through get here.
        val url = s.link?.let { Links.safe(it) }
        if (url != null) withLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = c.accentText, textDecoration = TextDecoration.Underline))), body) else body()
    }
}

/** The address under [offset] of a text made by [spansToAnnotated], if any. */
fun AnnotatedString.linkAt(offset: Int): String? =
    if (offset < 0 || offset >= length) null else getLinkAnnotations(offset, offset + 1).firstNotNullOfOrNull { (it.item as? LinkAnnotation.Url)?.url }

/** The address drawn at [p], if a link's own letters are there (not the empty space after a line that ends in one). */
fun AnnotatedString.linkUnder(l: androidx.compose.ui.text.TextLayoutResult, p: androidx.compose.ui.geometry.Offset): String? {
    if (l.lineCount == 0 || p.y < 0f || p.y > l.getLineBottom(l.lineCount - 1)) return null
    val line = l.getLineForVerticalPosition(p.y)
    if (p.x < l.getLineLeft(line) || p.x > l.getLineRight(line)) return null
    val o = l.getOffsetForPosition(p)
    return linkAt(o) ?: linkAt(o - 1)
}

/**
 * Text whose links can be tapped (the link itself does that) and long-pressed for Copy link. The long press is watched on the way
 * down to the link, so it works although the message around it has its own long-press menu; everywhere off a link nothing is taken
 * and that menu still opens.
 */
@Composable
fun LinkText(
    text: AnnotatedString, style: androidx.compose.ui.text.TextStyle, color: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier,
    textAlign: androidx.compose.ui.text.style.TextAlign? = null, onTextLayout: (androidx.compose.ui.text.TextLayoutResult) -> Unit = {},
) {
    if (!text.hasLinkAnnotations(0, text.length)) { Text(text, style = style, color = color, modifier = modifier, textAlign = textAlign, onTextLayout = onTextLayout); return }
    val c = Hearth.colors
    val clip = LocalClipboardManager.current
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val layout = remember { arrayOfNulls<androidx.compose.ui.text.TextLayoutResult>(1) }
    val current by androidx.compose.runtime.rememberUpdatedState(text)
    var held by remember { mutableStateOf<String?>(null) }
    Box(
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val url = layout[0]?.let { current.linkUnder(it, down.position) } ?: return@awaitEachGesture
                var lifted = false
                withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation(PointerEventPass.Initial); lifted = true }
                if (lifted) return@awaitEachGesture                 // a tap (the link opens itself) or a scroll
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                held = url
                // The finger is still down: take the rest of this press so lifting it does not also open the link.
                do { val e = awaitPointerEvent(PointerEventPass.Initial); e.changes.forEach { it.consume() } } while (e.changes.any { it.pressed })
            }
        },
        propagateMinConstraints = true,
    ) {
        Text(text, style = style, color = color, textAlign = textAlign, onTextLayout = { layout[0] = it; onTextLayout(it) })
        DropdownMenu(held != null, { held = null }, containerColor = c.raised) {
            val url = held.orEmpty()
            Text(url.take(120), style = HearthType.caption, color = c.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 260.dp).padding(horizontal = 12.dp, vertical = 6.dp))
            DropdownMenuItem(text = { Text("Copy link", style = HearthType.rowTitle, color = c.text) }, onClick = { clip.setText(AnnotatedString(url)); held = null })
            DropdownMenuItem(text = { Text("Open link", style = HearthType.rowTitle, color = c.text) }, onClick = { held = null; runCatching { uri.openUri(url) } })
        }
    }
}

@Composable
fun MarkdownText(text: String, streaming: Boolean) {
    // A reply that was streaming is replaced by its settled copy (another list item): that copy carries on from what was on screen.
    val handoff = remember { if (streaming) null else StreamHandoff.take(text) }
    var settled by remember { mutableStateOf(false) }
    // The same list item can flip from streaming to settled in place: it keeps flowing out until everything is shown.
    var streamed by remember { mutableStateOf(streaming) }
    androidx.compose.runtime.SideEffect { if (streaming) streamed = true }
    if ((streaming || streamed || handoff != null) && !settled) { StreamingMarkdown(text, streaming, handoff ?: 0) { settled = true }; return }
    val blocks = remember(text) { Markdown.parse(text) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { blocks.forEachIndexed { idx, b -> androidx.compose.runtime.key(idx) { BlockView(b, idx, false) } } }
}

/**
 * A reply that is still arriving. Text is released by the frame clock at an even pace (see [Pacer]) and the newest text fades out under
 * a soft gradient at the tail; blocks that are not whole yet are held back and appear once, whole. Work per frame is append-only
 * (see [StreamModel]): finished blocks are parsed once, only the open paragraph is parsed again.
 */
@Composable
private fun StreamingMarkdown(text: String, live: Boolean, startShown: Int, onSettled: () -> Unit) {
    val env = dev.dickey.hearth.reply.LocalReplyEnv.current
    val pacer = remember { Pacer(calm = env.reduceMotion).also { it.seed(startShown.coerceAtMost(text.length)) } }
    val latest by androidx.compose.runtime.rememberUpdatedState(text)
    val liveNow by androidx.compose.runtime.rememberUpdatedState(live)
    val settle by androidx.compose.runtime.rememberUpdatedState(onSettled)
    val shown = androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(pacer.shown) }
    LaunchedEffect(Unit) {
        // One clock: the frame clock's own time while text is being revealed (frame by frame), plain elapsed time while caught up (a slow poll).
        var clock = 0L; var lastFrame = -1L
        while (true) {
            val dt: Long
            if (pacer.caughtUp(latest, liveNow) && pacer.shown >= latest.length) {
                val t0 = System.nanoTime(); kotlinx.coroutines.delay(60); dt = (System.nanoTime() - t0) / 1_000_000; lastFrame = -1L
            } else {
                val f = androidx.compose.runtime.withFrameNanos { it }
                dt = if (lastFrame < 0) 16 else ((f - lastFrame) / 1_000_000).coerceAtMost(100); lastFrame = f
            }
            clock += dt
            val n = pacer.step(latest, dt, clock, liveNow)
            if (n != shown.intValue) shown.intValue = n
            if (!liveNow && n >= latest.length) { settle(); break }
        }
    }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { if (pacer.shown < latest.length) StreamHandoff.put(latest, pacer.shown) } }
    val model = remember { StreamModel() }
    val snap = model.update(text.take(shown.intValue))
    val stableBlocks = snap.stable; val tailBlocks = snap.tail
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        stableBlocks.forEachIndexed { idx, b -> androidx.compose.runtime.key(idx) { Box(Modifier.fadeInOnce(b.isRich())) { BlockView(b, idx, false) } } }
        tailBlocks.forEachIndexed { i, b ->
            val idx = stableBlocks.size + i
            androidx.compose.runtime.key(idx, b::class) { Box(Modifier.fadeInOnce(b.isRich())) { BlockView(b, idx, i == tailBlocks.lastIndex && !env.reduceMotion) } }
        }
        val last = tailBlocks.lastOrNull() ?: stableBlocks.lastOrNull()
        if (last == null || (last !is MdBlock.Para && last !is MdBlock.Item)) StreamCaret()
    }
}

fun MdBlock.isRich() = this !is MdBlock.Para && this !is MdBlock.Heading && this !is MdBlock.Item && this !is MdBlock.Quote && this !is MdBlock.Rule

@Composable
fun BlockView(b: MdBlock, idx: Int, caret: Boolean) {
    val c = Hearth.colors
    when (b) {
        is MdBlock.Para -> TextWithCaret(spansToAnnotated(b.spans, c), HearthType.rowTitle, caret)
        is MdBlock.Heading -> LinkText(spansToAnnotated(b.spans, c), style = HearthType.rowTitle.copy(fontWeight = FontWeight.SemiBold, fontSize = if (b.level <= 2) 18.sp else 16.sp), color = c.text)
        is MdBlock.Item -> Row(Modifier.padding(start = (b.indent * 16).dp)) {
            Text(b.marker, style = HearthType.rowTitle, color = c.textSecondary, modifier = Modifier.widthIn(min = 24.dp))
            TextWithCaret(spansToAnnotated(b.spans, c), HearthType.rowTitle, caret)
        }
        is MdBlock.Quote -> Row(Modifier.height(androidx.compose.foundation.layout.IntrinsicSize.Min)) {
            Box(Modifier.padding(end = 12.dp).size(width = 2.dp, height = 24.dp).background(c.track))
            LinkText(spansToAnnotated(b.spans, c), style = HearthType.rowTitle, color = c.textSecondary)
        }
        is MdBlock.Code -> CodeBlockView(b)
        MdBlock.Rule -> HorizontalDivider(color = c.hairline)
        is MdBlock.Table -> TableView(b, idx)
        is MdBlock.Checklist -> ChecklistView(b, idx)
        is MdBlock.Callout -> CalloutView(b)
        is MdBlock.MathBlock -> MathView(b)
        is MdBlock.Mermaid -> MermaidView(b)
        is MdBlock.Picture -> PictureView(b)
        is MdBlock.FileLink -> FileView(b)
        is MdBlock.Chart -> ChartView(b, idx)
        is MdBlock.Card -> CardView(b)
        is MdBlock.Calc -> CalcView(b, idx)
        is MdBlock.Artifact -> ArtifactCard(b)
        is ChoicesBlock -> ChoicesView(b)
        is FormBlock -> FormView(b)
        is MapBlock -> MapView(b)
        is WeatherBlock -> WeatherView(b)
        is AudioBlock -> AudioView(b)
        is DeviceBlock -> DeviceView(b)
        is DetailsBlock -> DetailsView(b, idx)
        is DiffBlock -> DiffView(b)
        is TimelineBlock -> TimelineView(b)
        is BoardBlock -> BoardView(b)
        is CompareBlock -> CompareView(b)
        is StepsBlock -> StepsView(b)
        is GaugeBlock -> GaugeView(b)
        is SourcesBlock -> SourcesView(b)
        is UiBlock -> UiView(b)
        is UiFailed -> UiFailedView(b)
    }
}

/** A rich block that appears while a reply streams fades in once (180 ms). Nothing else about it moves. */
@Composable
fun Modifier.fadeInOnce(enabled: Boolean): Modifier {
    val env = dev.dickey.hearth.reply.LocalReplyEnv.current
    if (!enabled || env.reduceMotion) return this
    val a = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { a.animateTo(1f, androidx.compose.animation.core.tween(dev.dickey.hearth.ui.theme.Motion.STANDARD)) }
    return this.graphicsLayer { alpha = a.value }
}

/** [fade] = the newest line of a streaming reply: its last ~32 characters fade out toward the reveal edge, as one gradient. */
@Composable
private fun TextWithCaret(text: AnnotatedString, style: androidx.compose.ui.text.TextStyle, fade: Boolean) {
    val c = Hearth.colors
    if (!fade) { LinkText(text, style = style, color = c.text); return }
    val holder = remember { arrayOfNulls<androidx.compose.ui.text.TextLayoutResult>(1) }
    LinkText(
        text, style = style, color = c.text, onTextLayout = { holder[0] = it },
        modifier = Modifier.graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }.drawWithContent {
            drawContent()
            val l = holder[0] ?: return@drawWithContent
            if (l.lineCount == 0) return@drawWithContent
            val line = l.lineCount - 1
            val end = l.getLineEnd(line, visibleEnd = true).coerceAtMost(text.length)
            val from = maxOf(l.getLineStart(line), end - 32)
            val x0 = l.getHorizontalPosition(from, true); val x1 = l.getLineRight(line)
            if (x1 - x0 < 1f) return@drawWithContent
            val top = l.getLineTop(line)
            drawRect(
                androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(androidx.compose.ui.graphics.Color.Black, androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.1f)), startX = x0, endX = x1),
                topLeft = androidx.compose.ui.geometry.Offset(x0, top), size = androidx.compose.ui.geometry.Size(x1 - x0 + 4f, l.getLineBottom(line) - top),
                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
            )
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AssistantBlock(item: AssistantItem, onRetry: () -> Unit, last: Boolean = false, canRetry: Boolean = true, speaking: Boolean = false, onSpeak: () -> Unit = {}, lastRun: LastRun? = null) {
    val c = Hearth.colors
    var menu by remember { mutableStateOf(false) }
    val clip = LocalClipboardManager.current
    Column(Modifier.fillMaxWidth()) {
        if (item.automation != null && (item.text.isNotEmpty() || item.streaming)) AutomationLabel(item.automation)
        if (item.text.isNotEmpty() || item.streaming) Box {
            Box(Modifier.fillMaxWidth().combinedClickable(onClick = {}, onLongClick = { menu = true })) {
                androidx.compose.runtime.CompositionLocalProvider(dev.dickey.hearth.reply.LocalMsg provides dev.dickey.hearth.reply.MsgCtx(item.key, item.entryId, item.streaming)) { MarkdownText(item.text, item.streaming) }
            }
            DropdownMenu(menu, { menu = false }, containerColor = c.raised) {
                DropdownMenuItem(text = { Text("Copy", style = HearthType.rowTitle, color = c.text) }, onClick = { clip.setText(AnnotatedString(item.text)); menu = false })
                if (!item.server) DropdownMenuItem(text = { Text("Retry", style = HearthType.rowTitle, color = if (last && canRetry) c.text else c.textMuted) }, enabled = last && canRetry, onClick = { menu = false; onRetry() })
                DropdownMenuItem(text = { Text("Read aloud", style = HearthType.rowTitle, color = c.text) }, onClick = { menu = false; onSpeak() })
            }
        }
        if (last && !item.streaming && lastRun != null && !item.server) Text(ChatLogic.lastRunLine(lastRun), style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(top = 4.dp))
        // Under the last reply only: Copy, Retry, Read aloud. What the server said itself has no model to try again with.
        if (last && !item.streaming && item.text.isNotEmpty()) Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(0.dp)) {
            IconTap(HIcons.Copy, "Copy", c.textSecondary, { clip.setText(AnnotatedString(item.text)) })
            if (!item.server) IconTap(HIcons.Retry, "Retry", if (canRetry) c.textSecondary else c.textMuted, { if (canRetry) onRetry() })
            IconTap(HIcons.Speak, "Read aloud", if (speaking) c.accentText else c.textSecondary, onSpeak)
        }
        if (item.error != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(item.error, style = HearthType.body, color = c.error)
            if (!item.server) TextAction("Retry", onRetry)
        }
    }
}

@Composable
fun StepRowView(step: StepItem, now: Long, frozen: Boolean = false) {
    val c = Hearth.colors
    var open by remember { mutableStateOf(false) }
    // A saved copy does not know whether a step is still going: no pulse, no timer.
    val live = step.status == StepStatus.Running && !frozen
    val failed = step.status == StepStatus.Failed
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).clickable { open = !open }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                live -> Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) { RunDot() }
                // A command that failed is routine work, not an alarm: grey, like the rest of the card.
                failed -> HIcon(HIcons.Close, "Failed", c.textMuted, size = 16.dp)
                else -> HIcon(when (step.kind) { StepKind.Search -> HIcons.Search; StepKind.Read -> HIcons.Globe; StepKind.Thought -> HIcons.Thought; StepKind.Tool -> HIcons.Tool }, null, c.textSecondary, size = 16.dp)
            }
            Text(StepText.title(step), style = HearthType.body, color = if (live) c.text else if (step.status == StepStatus.Stopped) c.textMuted else c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (failed) Text("Failed", style = HearthType.body, color = c.textMuted)
            if (step.status == StepStatus.Stopped) Text("Stopped", style = HearthType.body, color = c.textMuted)
            if (live) StepText.elapsed(step, now)?.let { Text(it, style = HearthType.caption, color = c.textMuted) }
            HIcon(if (open) HIcons.ChevronDown else HIcons.Chevron, null, c.textMuted, size = 16.dp)
        }
        if (open) Column(Modifier.fillMaxWidth().padding(start = 24.dp, bottom = 8.dp).clip(RoundedCornerShape(8.dp)).background(c.surface).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (step.input.isNotBlank()) Text(step.input.take(2000), style = HearthType.code, color = c.textSecondary)
            if (!step.output.isNullOrBlank()) Text(step.output.take(4000), style = HearthType.code, color = c.text)
            if (step.input.isBlank() && step.output.isNullOrBlank()) Text("No details", style = HearthType.caption, color = c.textMuted)
        }
    }
}

/**
 * The work card (mockup B): a surface card with a kicker header. Collapsed it is just the header;
 * expanded it holds the steps inside the card, so the header stays tappable to collapse again.
 * A long card draws its newest rows only; the rest come a page at a time.
 */
@Composable
fun WorkingCard(
    group: Row.Working,
    now: Long = System.currentTimeMillis(),
    subagentStatuses: Map<String, SubagentStatus> = emptyMap(),
    approvals: List<dev.dickey.hearth.model.ApprovalCard> = emptyList(),
    onToggle: () -> Unit = {},
    onApprove: (String, Boolean) -> Unit = { _, _ -> },
    onAlways: (String) -> Unit = {},
    onSendText: (String) -> Unit = {},
    onRetry: () -> Unit = {},
    canRetry: Boolean = false,
    speaking: String? = null,
    onSpeak: (String, String) -> Unit = { _, _ -> },
) {
    val c = Hearth.colors
    val meta = ChatLogic.workingMeta(group.items, group.state, now)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface).padding(12.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = onToggle), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (group.state) {
                WorkState.Live -> RunDot()
                WorkState.Unknown -> Dot(c.textMuted)
                WorkState.Done -> Dot(c.success)
            }
            Text(ChatLogic.workingLabel(group.state).uppercase(), style = HearthType.captionHeading, color = c.textSecondary)
            Text(meta, style = HearthType.caption, color = c.textMuted, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            HIcon(if (group.expanded) HIcons.ChevronDown else HIcons.Chevron, null, c.textMuted, size = 16.dp)
        }
        if (group.expanded) {
            var shown by remember(group.key) { mutableStateOf(ChatLogic.CARD_PAGE) }
            val rows = remember(group.items, shown) { ChatLogic.cardRows(group.items, shown) }
            rows.forEach { row ->
                HorizontalDivider(color = c.hairline)
                when (row) {
                    is CardRow.Earlier -> Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable(role = androidx.compose.ui.semantics.Role.Button) { shown += ChatLogic.CARD_PAGE }, verticalAlignment = Alignment.CenterVertically) {
                        Text("Show earlier steps", style = HearthType.label, color = c.accentText, modifier = Modifier.weight(1f))
                        Text("${row.hidden} more", style = HearthType.caption, color = c.textMuted)
                    }
                    is CardRow.Unnamed -> Row(Modifier.fillMaxWidth().heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HIcon(HIcons.Tool, null, c.textMuted, size = 16.dp)
                        Text(ChatLogic.unnamedLine(row.count), style = HearthType.body, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    is CardRow.One -> {
                        val item = row.item
                        when (item) {
                            is StepItem -> {
                                val sub = subagentStatuses[item.key.removePrefix("t:")]
                                if (SubagentCardLogic.renderable(sub)) SubagentCardView(sub!!, onRetry = { onSendText(sub.description) }) else StepRowView(item, now, frozen = group.state == WorkState.Unknown)
                            }
                            // A note between steps: readable as text, with room around it.
                            is AssistantItem -> Box(Modifier.padding(vertical = 8.dp)) { AssistantBlock(item, onRetry, last = false, canRetry = canRetry, speaking = speaking == item.key, onSpeak = { onSpeak(item.key, item.text) }) }
                            else -> {}
                        }
                        approvals.filter { it.after == item.key }.forEach { ApprovalCardView(it, { onApprove(it.id, true) }, { onApprove(it.id, false) }, { onAlways(it.id) }) }
                    }
                }
            }
        }
    }
}

/** One quiet grey line that is not a message: "Stopped", "Ended without a reply". */
@Composable
fun NoteLine(text: String) {
    Text(text, style = HearthType.caption, color = Hearth.colors.textMuted, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
}

@Composable
fun AwayDivider() {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.weight(1f).height(1.dp).background(c.hairline))
        Text("WHILE YOU WERE AWAY", style = HearthType.captionHeading, color = c.textMuted)
        Box(Modifier.weight(1f).height(1.dp).background(c.hairline))
    }
}

/** Marks a message that came from an automation: a small label and a quiet rule, nothing else. */
@Composable
fun AutomationLabel(name: String) {
    val c = Hearth.colors
    Row(Modifier.padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(width = 2.dp, height = 14.dp).background(c.track))
        Text("AUTOMATION · ${name.uppercase()}", style = HearthType.captionHeading, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The automation's own prompt: a label only, the answer is what matters. */
@Composable
fun AutomationNote(name: String) { AutomationLabel(name) }

/** "New · 9:41 AM": everything above it is history the assistant no longer sees. */
@Composable
fun FreshDivider(time: Long?) {
    val c = Hearth.colors
    val label = time?.let { "NEW · " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(it)).uppercase() } ?: "NEW"
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.weight(1f).height(1.dp).background(c.hairline))
        Text(label, style = HearthType.captionHeading, color = c.textMuted)
        Box(Modifier.weight(1f).height(1.dp).background(c.hairline))
    }
}

/** "Earlier: Trip planning" (closed) or the same with the turns below it (open). Tap flips it. */
@Composable
fun EarlierRow(title: String, open: Boolean, more: Boolean = false, onClick: () -> Unit) {
    val c = Hearth.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(c.surface).clickable(onClickLabel = if (open) "Close" else "Open", onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(if (more) title else "Earlier: $title", style = HearthType.body, color = c.textSecondary, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (!more) Text(if (open) "−" else "+", style = HearthType.title, color = c.textMuted)
    }
}

/** "Live · 3 min": the turns below were a spoken conversation. */
@Composable
fun LiveDivider(minutes: Int) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.weight(1f).height(1.dp).background(c.hairline))
        Text("LIVE · $minutes MIN", style = HearthType.captionHeading, color = c.textMuted)
        Box(Modifier.weight(1f).height(1.dp).background(c.hairline))
    }
}

/** "Compacted · 48k to 6k tokens"; tap shows the summary that replaced the earlier turns. */
@Composable
fun CompactMarker(item: CompactItem) {
    val c = Hearth.colors
    var open by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = !open }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HIcon(HIcons.Tool, null, c.textMuted, size = 16.dp)
            Text("Compacted", style = HearthType.caption, color = c.textSecondary)
            item.tokensBefore?.let { Text("${it / 1000}k tokens before", style = HearthType.caption, color = c.textMuted) }
            Box(Modifier.weight(1f))
            HIcon(if (open) HIcons.ChevronDown else HIcons.Chevron, null, c.textMuted, size = 16.dp)
        }
        if (open && item.summary.isNotBlank()) Text(item.summary, style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(bottom = 8.dp))
    }
}
