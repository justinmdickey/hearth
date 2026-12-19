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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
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
fun UserBubble(item: UserItem) {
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
                if (item.text.isNotEmpty()) Text(item.text, style = HearthType.rowTitle, color = c.text)
            }
            DropdownMenu(menu, { menu = false }, containerColor = c.raised) {
                DropdownMenuItem(text = { Text("Copy", style = HearthType.rowTitle, color = c.text) }, onClick = { clip.setText(AnnotatedString(item.text)); menu = false })
            }
        }
        if (item.queued) Text("Queued", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(top = 4.dp, end = 4.dp))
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
            color = if (s.link != null) c.accentText else androidx.compose.ui.graphics.Color.Unspecified,
            textDecoration = if (s.link != null) TextDecoration.Underline else null,
        )
        withStyle(if (s.math != null) style.copy(fontStyle = FontStyle.Italic, fontFamily = FontFamily.Serif) else style) { append(if (s.math != null) dev.dickey.hearth.reply.TexInline.of(s.math) else s.text) }
    }
}

@Composable
fun MarkdownText(text: String, streaming: Boolean) {
    if (streaming) { StreamingMarkdown(text); return }
    val blocks = remember(text) { Markdown.parse(text) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { blocks.forEachIndexed { idx, b -> androidx.compose.runtime.key(idx) { BlockView(b, idx, false) } } }
}

/** What the tail paragraph needs to fade its newest words: the pacer and its clock. */
class StreamFade(val pacer: Pacer, val clockMs: androidx.compose.runtime.LongState)
val LocalStreamFade = androidx.compose.runtime.compositionLocalOf<StreamFade?> { null }

/**
 * A reply that is still arriving. Text is released at a steady pace (see [Pacer]) and each new word fades in; blocks that are not
 * whole yet are held back and appear once, whole. Only the tail is parsed and drawn each frame: everything before the last blank line is
 * parsed once and its blocks are the same objects on every frame, so Compose skips them.
 */
@Composable
private fun StreamingMarkdown(text: String) {
    val env = dev.dickey.hearth.reply.LocalReplyEnv.current
    val pacer = remember { Pacer() }
    val latest by androidx.compose.runtime.rememberUpdatedState(text)
    val shown = androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val clock = androidx.compose.runtime.remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    // Frames run only while there is something to reveal or fade; the next burst of text restarts this.
    LaunchedEffect(text.length) {
        var last = androidx.compose.runtime.withFrameNanos { it }
        while (true) {
            val now = androidx.compose.runtime.withFrameNanos { it }
            val ms = now / 1_000_000
            val n = pacer.step(latest, (now - last) / 1_000_000, ms)
            last = now
            if (n != shown.intValue) shown.intValue = n
            if (!env.reduceMotion && pacer.slices.isNotEmpty()) { clock.longValue = ms; pacer.fades(ms) }
            if (n >= latest.length && (env.reduceMotion || pacer.slices.isEmpty())) break
        }
    }
    val vis = StreamCut.visible(text.take(shown.intValue))
    val (stable, tail) = remember(vis) { StreamSplit.split(vis) }
    val stableBlocks = remember(stable) { Markdown.parse(stable) }
    val tailBlocks = remember(tail, stableBlocks) { Markdown.parse(tail, stableBlocks.count { it is MdBlock.Checklist }) }
    val fade = remember(pacer) { StreamFade(pacer, clock) }
    androidx.compose.runtime.CompositionLocalProvider(LocalStreamFade provides if (env.reduceMotion) null else fade) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            stableBlocks.forEachIndexed { idx, b -> androidx.compose.runtime.key(idx) { Box(Modifier.fadeInOnce(b.isRich())) { BlockView(b, idx, false) } } }
            tailBlocks.forEachIndexed { i, b ->
                val idx = stableBlocks.size + i
                androidx.compose.runtime.key(idx, b::class) { Box(Modifier.fadeInOnce(b.isRich())) { BlockView(b, idx, i == tailBlocks.lastIndex) } }
            }
            val last = tailBlocks.lastOrNull() ?: stableBlocks.lastOrNull()
            if (last == null || (last !is MdBlock.Para && last !is MdBlock.Item)) StreamCaret()
        }
    }
}

fun MdBlock.isRich() = this !is MdBlock.Para && this !is MdBlock.Heading && this !is MdBlock.Item && this !is MdBlock.Quote && this !is MdBlock.Rule

@Composable
fun BlockView(b: MdBlock, idx: Int, caret: Boolean) {
    val c = Hearth.colors
    when (b) {
        is MdBlock.Para -> TextWithCaret(spansToAnnotated(b.spans, c), HearthType.rowTitle, caret)
        is MdBlock.Heading -> Text(spansToAnnotated(b.spans, c), style = HearthType.rowTitle.copy(fontWeight = FontWeight.SemiBold, fontSize = if (b.level <= 2) 18.sp else 16.sp), color = c.text)
        is MdBlock.Item -> Row(Modifier.padding(start = (b.indent * 16).dp)) {
            Text(b.marker, style = HearthType.rowTitle, color = c.textSecondary, modifier = Modifier.widthIn(min = 24.dp))
            TextWithCaret(spansToAnnotated(b.spans, c), HearthType.rowTitle, caret)
        }
        is MdBlock.Quote -> Row(Modifier.height(androidx.compose.foundation.layout.IntrinsicSize.Min)) {
            Box(Modifier.padding(end = 12.dp).size(width = 2.dp, height = 24.dp).background(c.track))
            Text(spansToAnnotated(b.spans, c), style = HearthType.rowTitle, color = c.textSecondary)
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

@Composable
private fun TextWithCaret(text: AnnotatedString, style: androidx.compose.ui.text.TextStyle, caret: Boolean) {
    val c = Hearth.colors
    if (!caret) { Text(text, style = style, color = c.text); return }
    // The caret trails the last line: draw it as an inline block character.
    val t = rememberInfiniteTransition(label = "c")
    val a by t.animateFloat(1f, 0f, infiniteRepeatable(tween(500), RepeatMode.Reverse), label = "b")
    val fade = LocalStreamFade.current
    val now = fade?.clockMs?.value ?: 0L            // read here, so only this paragraph redraws as the words fade
    val fades = if (fade != null) fade.pacer.fades(now) else emptyList()
    val withCaret = buildAnnotatedString {
        append(text)
        // the newest words, newest last: from the end of the paragraph backwards, each step's characters at its own opacity
        var end = text.length
        for ((len, alpha) in fades.asReversed()) {
            val start = (end - len).coerceAtLeast(0)
            if (start < end) addStyle(SpanStyle(color = c.text.copy(alpha = alpha)), start, end)
            end = start
        }
        withStyle(SpanStyle(color = c.accentText.copy(alpha = a), background = c.accentText.copy(alpha = a))) { append("\u2002") }
    }
    Text(withCaret, style = style, color = c.text)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AssistantBlock(item: AssistantItem, onRetry: () -> Unit) {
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
                DropdownMenuItem(text = { Text("Retry", style = HearthType.rowTitle, color = c.text) }, onClick = { menu = false; onRetry() })
            }
        }
        if (item.error != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(item.error, style = HearthType.body, color = c.error)
            TextAction("Retry", onRetry)
        }
    }
}

@Composable
fun StepRowView(step: StepItem, now: Long) {
    val c = Hearth.colors
    var open by remember { mutableStateOf(false) }
    val live = step.status == StepStatus.Running
    val failed = step.status == StepStatus.Failed
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).clickable { open = !open }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                live -> Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) { RunDot() }
                failed -> HIcon(HIcons.Close, "Failed", c.error, size = 16.dp)
                else -> HIcon(when (step.kind) { StepKind.Search -> HIcons.Search; StepKind.Read -> HIcons.Globe; StepKind.Thought -> HIcons.Thought; StepKind.Tool -> HIcons.Tool }, null, c.textSecondary, size = 16.dp)
            }
            Text(StepText.title(step), style = HearthType.body, color = if (live) c.text else if (failed) c.error else if (step.status == StepStatus.Stopped) c.textMuted else c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (failed) Text("Failed", style = HearthType.body, color = c.error)
            if (step.status == StepStatus.Stopped) Text("Stopped", style = HearthType.body, color = c.textMuted)
            if (live) StepText.elapsed(step, now)?.let { Text(it, style = HearthType.caption, color = c.textMuted) }
            Spacer(Modifier.weight(1f))
            HIcon(if (open) HIcons.ChevronDown else HIcons.Chevron, null, c.textMuted, size = 16.dp)
        }
        if (open) Column(Modifier.fillMaxWidth().padding(start = 24.dp, bottom = 8.dp).clip(RoundedCornerShape(8.dp)).background(c.surface).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (step.input.isNotBlank()) Text(step.input.take(2000), style = HearthType.code, color = c.textSecondary)
            if (!step.output.isNullOrBlank()) Text(step.output.take(4000), style = HearthType.code, color = c.text)
            if (step.input.isBlank() && step.output.isNullOrBlank()) Text("No details", style = HearthType.caption, color = c.textMuted)
        }
    }
}

@Composable
fun FoldedRow(label: String, onClick: () -> Unit) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HIcon(HIcons.Tool, null, c.textMuted, size = 16.dp)
        Text(label, style = HearthType.body, color = c.textMuted)
        Spacer(Modifier.weight(1f)); HIcon(HIcons.Chevron, null, c.textMuted, size = 16.dp)
    }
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
