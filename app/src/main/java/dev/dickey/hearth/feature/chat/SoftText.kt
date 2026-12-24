package dev.dickey.hearth.feature.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.reply.LocalReplyEnv
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** False while a chat opens: what is there then was there before, and does not come in again. */
val LocalStreamFresh = compositionLocalOf { true }

/** A reply. One that streams comes in softly (see [Soft]); any other is simply there. */
@Composable
fun MarkdownText(text: String, streaming: Boolean) {
    val soft = rememberSoft(text, streaming, plain = false)
    if (soft == null) {
        val blocks = remember(text) { Markdown.parse(text) }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { blocks.forEachIndexed { idx, b -> key(idx) { BlockView(b, idx) } } }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        soft.blocks.forEachIndexed { idx, b -> key(idx, b.block::class) { SoftBlockView(b, idx) } }
    }
}

/** Skipped for every block that did not change. */
@Composable
private fun SoftBlockView(b: SoftBlock, idx: Int) = Box(Modifier.softBlock(b.runs, b.block)) { BlockView(b.block, idx, b.runs) }

/** Plain text that grows (what the model thinks): the same fade, without the blur. */
@Composable
fun SoftPlainText(text: String, streaming: Boolean, style: TextStyle, color: Color) {
    val soft = rememberSoft(text, streaming, plain = true)
    val b = soft?.blocks?.firstOrNull()
    if (soft == null || b == null) { if (soft == null) Text(text, style = style, color = color); return }
    val shown = (b.block as MdBlock.Code).text
    SoftText(AnnotatedString(shown), b.runs) { m, onLayout -> Text(shown, style = style, color = color, modifier = m, onTextLayout = onLayout) }
}

/** The stream behind this list item, driven by the frame clock as long as something moves. Null: the text was never seen streaming. */
@Composable
private fun rememberSoft(text: String, streaming: Boolean, plain: Boolean): SoftStream? {
    val calm = LocalReplyEnv.current.reduceMotion
    val fresh = LocalStreamFresh.current
    val pages = LocalReplyEnv.current.sealed != null
    fun start(seeded: Boolean) = SoftStream(calm, plain, pages).also { if (seeded) it.seed(text); if (!plain) StreamHandoff.put(it) }
    var soft by remember { mutableStateOf((if (plain) null else StreamHandoff.take(text)) ?: if (streaming) start(plain || !fresh) else null) }
    if (soft == null && streaming) soft = start(true)
    val s = soft ?: return null
    val latest by rememberUpdatedState(text)
    val live by rememberUpdatedState(streaming)
    LaunchedEffect(s) {
        val me = Any(); s.owner = me
        try {
            while (true) {
                // Another row has it. Should that one leave the screen, this one goes on with it.
                if (s.owner !== me) { snapshotFlow { s.owner }.first { it == null }; s.owner = me }
                if (s.resting(latest, live)) {
                    val news = suspend { snapshotFlow { Triple(latest, live, s.owner) }.first { it.third !== me || !s.resting(it.first, it.second) } }
                    if (s.done) { StreamHandoff.drop(s); news() }
                    // Half a word is let go when nothing more comes for a while.
                    else if (s.pace.holding(s.now)) withTimeoutOrNull(50) { news() } else news()
                }
                if (s.owner !== me) continue
                // No frame for a while although one was asked for: the app was not on screen.
                val asked = android.os.SystemClock.uptimeMillis(); val t = withFrameNanos { it } / 1_000_000
                if (s.owner === me) s.step(latest, live, t, away = android.os.SystemClock.uptimeMillis() - asked > Soft.AWAY_MS)
            }
        } finally { if (s.owner === me) s.owner = null }
    }
    // An answer that has ended never depends on an animation: whatever kept it from finishing in time, it is then simply there.
    LaunchedEffect(s, streaming, text) {
        if (streaming) return@LaunchedEffect
        delay(Soft.LATEST_MS)
        if (!s.done || !s.rested || s.text != text) { StreamHandoff.drop(s); soft = null }
    }
    return s
}

/** What comes in as one: a table, a frame of code. Text is not faded here but word by word, see [SoftText]. */
private fun Modifier.softBlock(r: SoftRuns, b: MdBlock): Modifier = when {
    r.fade.born == BlockFade.STILL || (b !is MdBlock.Code && SoftStream.lengthOf(b) > 0) -> this
    // Each thing drawn takes the opacity itself: a layer around words that fade would hide them until it is at full strength.
    else -> graphicsLayer { compositingStrategy = if (b is MdBlock.Code) CompositingStrategy.ModulateAlpha else CompositingStrategy.Auto; alpha = r.fade.alphaAt(0, r) }
}

/** A mark beside words (a bullet, a tick box, the line of a quote) comes in with the first word after it, which starts at [from]. */
fun Modifier.softMark(r: SoftRuns?, from: Int = 0): Modifier = if (r == null) this else graphicsLayer { alpha = r.fade.alphaAt(from, r) }

private fun BlockFade.alphaAt(from: Int, r: SoftRuns): Float {
    val at = if (length == 0) born else (runs.firstOrNull { from < it.end } ?: return 1f).let { if (it.start <= from) it.born else return 1f }
    return if (BlockFade.over(at, r.stream.time)) 1f else BlockFade.progress(at, r.stream.now)
}

/** Something small that appears while the person watches (a step of the work) fades in once, without a blur. */
@Composable
fun Modifier.softIn(on: Boolean): Modifier {
    val calm = LocalReplyEnv.current.reduceMotion; val fresh = LocalStreamFresh.current
    val a = remember { if (on && fresh && !calm) Animatable(0f) else null } ?: return this
    LaunchedEffect(a) { a.animateTo(1f, tween(Soft.FADE_MS.toInt(), easing = LinearOutSlowInEasing)) }
    return graphicsLayer { alpha = a.value }
}

/**
 * A text whose newest words come in. The words are drawn from the finished layout of the text, each run on a layer of its own that only
 * changes its opacity and blur; the rest is recorded once per change of the text. Nothing here composes or measures again per frame.
 * [from] = where this text starts in the words of its block (the rows of a checklist).
 */
@Composable
fun SoftText(text: AnnotatedString, runs: SoftRuns?, from: Int = 0, content: @Composable (Modifier, (TextLayoutResult) -> Unit) -> Unit) {
    if (runs == null) { content(Modifier) { }; return }
    val gc = LocalGraphicsContext.current
    val ink = remember(gc) { SoftInk(gc) }
    content(Modifier.drawWithContent { ink.draw(this, text, runs, from) }) { ink.layout = it }
}

private class SoftInk(private val gc: GraphicsContext) : RememberObserver {
    var layout: TextLayoutResult? = null
    private class Piece(val run: BlockFade.Run, val layer: GraphicsLayer) { var step = -1 }
    private var still: GraphicsLayer? = null
    private var pieces = emptyList<Piece>()
    private var recorded: TextLayoutResult? = null

    fun draw(d: ContentDrawScope, text: AnnotatedString, r: SoftRuns, from: Int): Unit = with(d) {
        val l = layout
        val runs = r.fade.runs
        // Read the clock only while something fades: a still text is not drawn again.
        val now = if (runs.all { BlockFade.over(it.born, r.stream.time) }) r.stream.time else r.stream.now
        val alive = runs.filter { !BlockFade.over(it.born, now) && it.start - from < text.length && it.end > from }
        if (l == null || alive.isEmpty() || l.layoutInput.text.length != text.length) { release(); drawContent(); return@with }
        val pad = if (r.blur) (Soft.BLUR_PX * 3).dp.toPx() else 1f
        if (recorded !== l || pieces.size != alive.size || pieces.firstOrNull()?.run !== alive.first()) {
            release(); recorded = l
            val moving = l.getPathForRange((alive.first().start - from).coerceAtLeast(0), text.length)
            still = gc.createGraphicsLayer().also { it.record { clipPath(moving, ClipOp.Difference) { this@with.drawContent() } } }
            pieces = alive.map { run ->
                val path = l.getPathForRange((run.start - from).coerceAtLeast(0), (run.end - from).coerceAtMost(text.length)); val b = path.getBounds()
                val x = floor(b.left - pad); val y = floor(b.top - pad)
                val layer = gc.createGraphicsLayer()
                layer.topLeft = IntOffset(x.toInt(), y.toInt())
                layer.record(IntSize(ceil(b.width + 2 * pad).toInt().coerceAtLeast(1), ceil(b.height + 2 * pad).toInt().coerceAtLeast(1))) { translate(-x, -y) { clipPath(path) { this@with.drawContent() } } }
                Piece(run, layer)
            }
        }
        still?.let { drawLayer(it) }
        for (p in pieces) {
            val k = BlockFade.progress(p.run.born, now)
            p.layer.alpha = k
            if (r.blur) { val s = ((1 - k) * STEPS).roundToInt(); if (s != p.step) { p.step = s; p.layer.renderEffect = if (s == 0) null else (Soft.BLUR_PX.dp.toPx() * s / STEPS).let { BlurEffect(it, it, TileMode.Decal) } } }
            drawLayer(p.layer)
        }
    }
    private fun release() { still?.let(gc::releaseGraphicsLayer); still = null; pieces.forEach { gc.releaseGraphicsLayer(it.layer) }; pieces = emptyList(); recorded = null }
    override fun onRemembered() {}
    override fun onForgotten() = release()
    override fun onAbandoned() = release()
    private companion object { const val STEPS = 12 }
}
