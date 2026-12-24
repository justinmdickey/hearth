package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.exp

/** Following the end of a text that grows: every frame a part of the way, so a new line does not make the page jump. */
object Glide {
    /** How far the end of the list is below the edge, in pixels; "far" when the last item is not even on screen. */
    fun left(l: LazyListState): Float {
        val i = l.layoutInfo; val last = i.visibleItemsInfo.lastOrNull() ?: return 0f
        if (last.index < i.totalItemsCount - 1) return Float.MAX_VALUE
        return (last.offset + last.size + i.afterContentPadding - i.viewportEndOffset).toFloat().coerceAtLeast(0f)
    }

    /** More than a screen: go there at once. */
    fun far(l: LazyListState) = left(l).let { it > 0 && it > l.layoutInfo.viewportSize.height }

    /** The part of [left] to go in a frame of [dtMs]; at least a pixel, never past the end. */
    fun step(left: Float, dtMs: Long, calm: Boolean): Float = if (calm) left else minOf(left, maxOf(1f, left * (1 - exp(-dtMs.toFloat() / Soft.GLIDE_MS))))

    /** Until the end is reached, the person takes the list, or [wanted] is over. */
    suspend fun run(l: LazyListState, calm: Boolean, wanted: () -> Boolean) {
        try {
            l.scroll {
                var last = -1L
                while (wanted()) {
                    val t = withFrameNanos { it } / 1_000_000
                    val left = left(l)
                    if (left <= 0f || left == Float.MAX_VALUE) break
                    scrollBy(step(left, if (last < 0) 16 else (t - last).coerceIn(1, 100), calm)); last = t
                }
            }
        } catch (e: CancellationException) { currentCoroutineContext().ensureActive() }        // the person's finger: theirs now
    }
}
